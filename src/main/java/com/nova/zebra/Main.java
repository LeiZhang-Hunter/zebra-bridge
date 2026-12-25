package com.nova.zebra;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.util.Map;
import java.util.LinkedHashMap;
import java.net.URI;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** Local HTTP bridge for configured ZPL network printers. */
public final class Main {
    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private static final int MAX_BODY = 1024 * 1024;
    private final ConfigurationStore configurations;
    private final String token;
    private MqttRuntime mqttRuntime;

    private Main(ConfigurationStore configurations, String token) {
        this.configurations = configurations;
        this.token = token;
    }

    public static void main(String[] args) throws Exception {
        var configurations = new ConfigurationStore(Path.of(args.length == 0 ? "bridge.properties" : args[0]));
        var settings = configurations.acquire().settings();
        configurations.release();
        String token = System.getenv().getOrDefault("ZEBRA_BRIDGE_TOKEN", "");
        var address = InetAddress.getByName(settings.host());
        if (!address.isLoopbackAddress() && token.isBlank()) {
            throw new IllegalArgumentException("Non-loopback binding requires ZEBRA_BRIDGE_TOKEN");
        }
        var server = HttpServer.create(new InetSocketAddress(address, settings.port()), 32);
        var executor = new ThreadPoolExecutor(8, 8, 0, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(32), new ThreadPoolExecutor.AbortPolicy());
        server.setExecutor(executor);
        var application = new Main(configurations, token);
        server.createContext("/", application::handle);
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            server.stop(5);
            executor.shutdownNow();
        }));
        var configPath = Path.of(args.length == 0 ? "bridge.properties" : args[0]).toAbsolutePath();
        application.mqttRuntime = new MqttRuntime(configurations, configPath);
        application.mqttRuntime.reload();
        Runtime.getRuntime().addShutdownHook(new Thread(application.mqttRuntime::close));
        server.start();
        System.out.println("Zebra bridge listening on port " + settings.port());
    }

    private void handle(HttpExchange exchange) throws IOException {
        try {
            if (serveAsset(exchange)) {
                return;
            }
            checkOrigin(exchange);
            if (!token.isEmpty() && !("Bearer " + token).equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
                throw new ApiError(401, "unauthorized", "A valid Bearer token is required");
            }
            Object data = route(exchange);
            respond(exchange, 200, Map.of("code", "ok", "data", data));
        } catch (ConfigurationStore.Conflict error) {
            respond(exchange, 409, Map.of("code", error.code, "message", error.getMessage()));
        } catch (ApiError error) {
            respond(exchange, error.status, Map.of("code", error.code, "message", error.getMessage()));
        } catch (Exception error) {
            respond(exchange, 500, Map.of("code", "internal_error", "message", "Internal bridge error"));
        } finally {
            exchange.close();
        }
    }

    private Object route(HttpExchange exchange) throws Exception {
        String path = exchange.getRequestURI().getPath();
        if (path.equals("/health")) {
            requireMethod(exchange, "GET");
            return Map.of("status", "up");
        }
        if (path.equals("/api/mqtt")) {
            if (exchange.getRequestMethod().equals("GET")) return configurations.mqttView();
            requireMethod(exchange, "PUT");
            var node = readJson(exchange);
            if (node == null || !node.isObject() || node.size() != 8
                    || !node.path("revision").isTextual() || !node.path("enabled").isBoolean()
                    || !node.path("username").isTextual() || !node.path("password").isTextual()
                    || node.path("username").textValue().length() > 256 || node.path("password").textValue().length() > 1024
                    || !node.path("broker").isTextual() || !node.path("clientId").isTextual()
                    || !node.path("topicPrefix").isTextual()
                    || !integerInRange(node.path("intervalSeconds"), 1, 3600)) {
                throw new ApiError(400, "invalid_configuration", "Invalid MQTT configuration");
            }
            String broker = node.get("broker").textValue();
            URI endpoint;
            try { endpoint = URI.create(broker); }
            catch (IllegalArgumentException invalid) {
                throw new ApiError(400, "invalid_configuration", "Invalid broker URI");
            }
            if (!("tcp".equals(endpoint.getScheme()) || "ssl".equals(endpoint.getScheme()))
                    || endpoint.getHost() == null || endpoint.getUserInfo() != null
                    || endpoint.getPort() < 1 || endpoint.getPort() > 65535
                    || endpoint.getRawQuery() != null || endpoint.getRawFragment() != null
                    || (endpoint.getPath() != null && !endpoint.getPath().isEmpty())
                    || !node.get("clientId").textValue().matches("[A-Za-z0-9_-]{1,64}")
                    || !node.get("topicPrefix").textValue().matches("[A-Za-z0-9_-]+(/[A-Za-z0-9_-]+)*")) {
                throw new ApiError(400, "invalid_configuration", "Invalid broker, client ID or topic prefix");
            }
            return mqttRuntime.save(node.get("revision").textValue(), Map.of(
                    "mqtt.username", node.get("username").textValue(), "mqtt.password", node.get("password").textValue(),
                    "mqtt.enabled", node.get("enabled").asText(), "mqtt.broker", broker,
                    "mqtt.client-id", node.get("clientId").textValue(),
                    "mqtt.topic-prefix", node.get("topicPrefix").textValue(),
                    "mqtt.interval-seconds", node.get("intervalSeconds").asText()));
        }
        if (path.equals("/api/config")) {
            if (exchange.getRequestMethod().equals("GET")) {
                return configurations.view();
            }
            requireMethod(exchange, "PUT");
            return saveConfiguration(readJson(exchange));
        }
        var snapshot = configurations.acquire();
        try {
            return printerRoute(exchange, snapshot);
        } finally {
            configurations.release();
        }
    }

    private Object printerRoute(HttpExchange exchange, ConfigurationStore.Snapshot snapshot) throws Exception {
        var settings = snapshot.settings();
        var printers = snapshot.printers();
        String path = exchange.getRequestURI().getPath();
        String[] parts = path.split("/", -1);
        if (parts.length != 4 || !parts[1].equals("printers")
                || !(parts[3].equals("jobs") || parts[3].equals("status"))) {
            throw new ApiError(404, "not_found", "Unknown endpoint");
        }
        boolean print = parts[3].equals("jobs");
        requireMethod(exchange, print ? "POST" : "GET");
        String id = parts[2];
        if (!settings.printers().containsKey(id)) {
            throw new ApiError(404, "printer_not_found", "Printer ID is not configured");
        }
        String zpl = print ? readZpl(exchange) : null;
        var lock = printers.lock(id);
        if (!lock.tryLock()) {
            throw new ApiError(409, "printer_busy", "Printer is processing another request");
        }
        try {
            return printers.execute(id, zpl);
        } catch (Exception error) {
            throw new ApiError(502, print ? "print_result_unknown" : "printer_unavailable",
                    print ? "Send failed; printing may have started. Check printer before retrying"
                            : "Unable to query printer status");
        } finally {
            lock.unlock();
        }
    }

    private JsonNode readJson(HttpExchange exchange) throws IOException {
        String contentType = exchange.getRequestHeaders().getFirst("Content-Type");
        if (contentType == null || !contentType.split(";", 2)[0].trim().equalsIgnoreCase("application/json")) {
            throw new ApiError(415, "unsupported_media_type", "Use application/json");
        }
        byte[] body = exchange.getRequestBody().readNBytes(MAX_BODY + 1);
        if (body.length > MAX_BODY) {
            throw new ApiError(413, "body_too_large", "Request exceeds 1 MiB");
        }
        JsonNode node;
        try {
            node = JSON.readTree(body);
        } catch (IOException error) {
            throw new ApiError(400, "invalid_json", "Malformed JSON body");
        }
        return node;
    }

    private String readZpl(HttpExchange exchange) throws IOException {
        var node = readJson(exchange);
        if (node == null || !node.isObject() || node.size() != 1 || !node.path("zpl").isTextual()) {
            throw new ApiError(400, "invalid_request", "Expected exactly one string field: zpl");
        }
        String zpl = node.get("zpl").textValue().strip();
        if (!zpl.startsWith("^XA") || !zpl.endsWith("^XZ")) {
            throw new ApiError(400, "invalid_zpl", "ZPL must start with ^XA and end with ^XZ");
        }
        return zpl;
    }

    private Object saveConfiguration(JsonNode node) throws IOException {
        if (node == null || !node.isObject() || node.size() != 3
                || !node.path("revision").isTextual() || !node.path("printers").isArray()
                || !integerInRange(node.path("timeoutMs"), 100, 60000) || node.path("printers").size() > 128) {
            throw new ApiError(400, "invalid_configuration", "Expected revision, timeoutMs (100-60000), and up to 128 printers");
        }
        Map<String, Settings.Printer> printers = new LinkedHashMap<>();
        for (var row : node.get("printers")) {
            if (!row.isObject() || row.size() != 3 || !row.path("id").isTextual()
                    || !row.path("host").isTextual() || !integerInRange(row.path("port"), 1, 65535)) {
                throw new ApiError(400, "invalid_configuration", "Each printer requires string id, string host and integer port");
            }
            String id = row.get("id").textValue();
            String host = row.get("host").textValue();
            if (!id.matches("[a-z0-9_-]{1,64}") || !Settings.validHost(host) || printers.containsKey(id)) {
                throw new ApiError(400, "invalid_configuration", "Invalid printer ID, address or duplicate ID");
            }
            printers.put(id, new Settings.Printer(host, row.get("port").intValue()));
        }
        return configurations.save(node.get("revision").textValue(), node.get("timeoutMs").intValue(), printers);
    }

    private boolean integerInRange(JsonNode node, int minimum, int maximum) {
        return node.isIntegralNumber() && node.canConvertToInt()
                && node.intValue() >= minimum && node.intValue() <= maximum;
    }

    private void checkOrigin(HttpExchange exchange) {
        String origin = exchange.getRequestHeaders().getFirst("Origin");
        if (origin == null) {
            return;
        }
        try {
            var uri = URI.create(origin);
            if (uri.getRawAuthority() != null && uri.getRawAuthority().equalsIgnoreCase(
                    exchange.getRequestHeaders().getFirst("Host")) && (uri.getScheme().equals("http")
                    || uri.getScheme().equals("https"))) {
                return;
            }
        } catch (IllegalArgumentException ignored) {
            // Reject malformed origins just like foreign origins.
        }
        throw new ApiError(403, "origin_forbidden", "Cross-origin requests are not allowed");
    }

    private boolean serveAsset(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getPath();
        String resource = switch (path) {
            case "/", "/index.html" -> "/web/index.html";
            case "/app.js" -> "/web/app.js";
            case "/style.css" -> "/web/style.css";
            default -> null;
        };
        if (resource == null) {
            return false;
        }
        requireMethod(exchange, "GET");
        try (var input = Main.class.getResourceAsStream(resource)) {
            if (input == null) {
                throw new ApiError(404, "not_found", "Asset is not packaged");
            }
            String type = path.endsWith(".js") ? "text/javascript" : path.endsWith(".css") ? "text/css" : "text/html";
            byte[] bytes = input.readAllBytes();
            exchange.getResponseHeaders().set("Content-Type", type + "; charset=utf-8");
            exchange.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
            exchange.getResponseHeaders().set("Cache-Control", "no-store");
            exchange.getResponseHeaders().set("Content-Security-Policy",
                    "default-src 'self'; script-src 'self'; style-src 'self'; img-src 'self' data:; "
                    + "object-src 'none'; base-uri 'none'; frame-ancestors 'none'; form-action 'self'");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
        }
        return true;
    }

    private void requireMethod(HttpExchange exchange, String method) {
        if (!exchange.getRequestMethod().equals(method)) {
            exchange.getResponseHeaders().set("Allow", method);
            throw new ApiError(405, "method_not_allowed", "Use " + method);
        }
    }

    private void respond(HttpExchange exchange, int status, Object body) throws IOException {
        byte[] bytes = JSON.writeValueAsBytes(body);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
    }

    private static final class ApiError extends RuntimeException {
        private final int status;
        private final String code;

        ApiError(int status, String code, String message) {
            super(message);
            this.status = status;
            this.code = code;
        }
    }
}

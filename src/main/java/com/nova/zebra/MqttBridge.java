package com.nova.zebra;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.eclipse.paho.client.mqttv3.*;
import org.eclipse.paho.client.mqttv3.persist.MemoryPersistence;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;

/** MQTT transport with durable, at-most-once command execution and replayable results. */
final class MqttBridge implements AutoCloseable {
    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private final ConfigurationStore configurations;
    private final MqttClient client;
    private final MqttConnectOptions options = new MqttConnectOptions();
    private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor();
    private final Path directory;
    private final String prefix;
    private final FileChannel channel;
    private final FileLock ownership;
    private final int interval;
    private volatile boolean closed;

    MqttBridge(ConfigurationStore configurations, Properties properties, Path base) throws Exception {
        this.configurations = configurations;
        prefix = properties.getProperty("mqtt.topic-prefix", "nova/zebra");
        if (!prefix.matches("[A-Za-z0-9_-]+(/[A-Za-z0-9_-]+)*")) {
            throw new IllegalArgumentException("Invalid MQTT topic prefix");
        }
        interval = Integer.parseInt(properties.getProperty("mqtt.interval-seconds", "5"));
        if (interval < 1 || interval > 3600) throw new IllegalArgumentException("Invalid MQTT polling interval");
        directory = base.resolve(properties.getProperty("mqtt.journal-directory", "runtime/jobs")).normalize();
        Files.createDirectories(directory);
        channel = FileChannel.open(directory.resolve(".lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        ownership = channel.tryLock();
        if (ownership == null) throw new IllegalStateException("MQTT journal is already in use");
        client = new MqttClient(properties.getProperty("mqtt.broker", "tcp://127.0.0.1:1883"),
                properties.getProperty("mqtt.client-id", "zebra-bridge"), new MemoryPersistence());
        options.setConnectionTimeout(5);
        options.setKeepAliveInterval(20);
        options.setCleanSession(true);
        String user = properties.getProperty("mqtt.username", System.getenv("ZEBRA_MQTT_USERNAME"));
        String password = properties.getProperty("mqtt.password", System.getenv("ZEBRA_MQTT_PASSWORD"));
        if (user != null) options.setUserName(user);
        if (password != null) options.setPassword(password.toCharArray());
        options.setWill(prefix + "/bridge/availability", JSON.writeValueAsBytes(Map.of("online", false)), 1, true);
        client.setTimeToWait(5000);
        recover();
        client.setCallback(new MqttCallback() {
            public void connectionLost(Throwable cause) { System.err.println("MQTT connection lost; reconnect pending"); }
            public void deliveryComplete(IMqttDeliveryToken token) {}
            public void messageArrived(String topic, MqttMessage message) throws Exception {
                if (message.isRetained()) return;
                if (message.getPayload().length > 65536) return;
                accept(topic, message.getPayload());
            }
        });
    }

    void start() {
        worker.scheduleWithFixedDelay(this::cycle, 0, interval, TimeUnit.SECONDS);
    }

    private synchronized void accept(String topic, byte[] payload) throws Exception {
        String id = topic.substring((prefix + "/").length());
        if (!id.endsWith("/command")) return;
        id = id.substring(0, id.length() - "/command".length());
        if (!id.matches("[a-z0-9_-]{1,64}")) return;
        JsonNode command;
        try { command = JSON.readTree(payload); } catch (Exception invalid) { return; }
        if (command == null || !command.isObject() || command.size() != 3
                || !command.path("jobId").isTextual() || !command.path("zpl").isTextual()
                || !command.path("expiresAt").isIntegralNumber() || !command.path("expiresAt").canConvertToLong()) return;
        String job = command.get("jobId").textValue();
        String zpl = command.get("zpl").textValue();
        if (!job.matches("[A-Za-z0-9_-]{1,64}") || !zpl.startsWith("^XA") || !zpl.endsWith("^XZ")) return;
        Path file = directory.resolve(id + "--" + job + ".json");
        if (Files.exists(file)) {
            var previous = JSON.readTree(Files.readAllBytes(file));
            if (!previous.path("zpl").asText().equals(zpl)) return;
            if (!previous.path("state").asText().equals("pending")) {
                ((com.fasterxml.jackson.databind.node.ObjectNode) previous).put("reported", false);
                write(file, previous);
            }
            return;
        }
        try (var entries = Files.list(directory)) {
            if (entries.filter(path -> path.toString().endsWith(".json")).count() >= 10000) {
                throw new IllegalStateException("MQTT journal capacity reached; archive records before accepting new jobs");
            }
        }
        var record = JSON.createObjectNode();
        record.put("printerId", id); record.put("jobId", job); record.put("zpl", zpl);
        record.put("expiresAt", command.get("expiresAt").longValue());
        record.put("state", "pending"); record.put("updatedAt", System.currentTimeMillis());
        write(file, record);
    }

    private void recover() throws Exception {
        try (var entries = Files.list(directory)) {
            for (Path file : entries.filter(path -> path.toString().endsWith(".json")).toList()) {
                var record = (com.fasterxml.jackson.databind.node.ObjectNode) JSON.readTree(Files.readAllBytes(file));
                if (record.path("state").asText().equals("sending")) {
                    record.put("state", "unknown");
                    write(file, record);
                }
            }
        }
    }

    private void cycle() {
        if (closed) return;
        try {
            if (!client.isConnected()) {
                client.connect(options);
                client.subscribe(prefix + "/+/command", 1);
                client.publish(prefix + "/bridge/availability", JSON.writeValueAsBytes(Map.of("online", true)), 1, true);
            }
            processJobs();
            poll();
        } catch (Exception failure) {
            System.err.println("MQTT cycle failed; will retry without resending uncertain print jobs");
        }
    }

    private synchronized void processJobs() throws Exception {
        try (var entries = Files.list(directory)) {
            for (Path file : entries.filter(path -> path.toString().endsWith(".json")).sorted().toList()) {
                if (closed) return;
                var record = (com.fasterxml.jackson.databind.node.ObjectNode) JSON.readTree(Files.readAllBytes(file));
                String state = record.path("state").asText();
                if (!state.equals("pending")) {
                    if (!record.path("reported").asBoolean()) {
                        publishResult(record); record.put("reported", true); write(file, record);
                    }
                    continue;
                }
                var snapshot = configurations.acquire();
                try {
                    String id = record.path("printerId").asText();
                    if (record.path("expiresAt").asLong() <= System.currentTimeMillis()
                            || !snapshot.settings().printers().containsKey(id)) {
                        record.put("state", "rejected");
                    } else {
                        var lock = snapshot.printers().lock(id);
                        if (!lock.tryLock()) continue;
                        try {
                            record.put("state", "sending"); write(file, record);
                            try {
                                snapshot.printers().execute(id, record.path("zpl").asText());
                                record.put("state", "sent");
                            } catch (Exception failure) { record.put("state", "unknown"); }
                        } finally { lock.unlock(); }
                    }
                    record.put("updatedAt", System.currentTimeMillis());
                    write(file, record);
                    publishResult(record);
                    record.put("reported", true); write(file, record);
                } finally { configurations.release(); }
            }
        }
    }

    private void publishResult(JsonNode record) throws Exception {
        publish(prefix + "/" + record.path("printerId").asText() + "/result", Map.of(
                "jobId", record.path("jobId").asText(), "printerId", record.path("printerId").asText(),
                "state", record.path("state").asText(), "completionConfirmed", false,
                "updatedAt", record.path("updatedAt").asLong()), false);
    }

    private void poll() throws Exception {
        var snapshot = configurations.acquire();
        try {
            for (String id : snapshot.settings().printers().keySet()) {
                if (closed) return;
                var lock = snapshot.printers().lock(id);
                if (!lock.tryLock()) continue;
                Map<String, Object> status = new LinkedHashMap<>();
                try {
                    try {
                        @SuppressWarnings("unchecked")
                        var values = (Map<String, Object>) snapshot.printers().execute(id, null);
                        status.putAll(values); status.put("online", true); status.put("valid", true);
                    } catch (Exception unavailable) {
                        status.put("printerId", id); status.put("online", false);
                        status.put("valid", false); status.put("ready", false);
                    }
                } finally { lock.unlock(); }
                status.put("collectedAt", System.currentTimeMillis());
                publish(prefix + "/" + id + "/status", status, false);
            }
        } finally { configurations.release(); }
    }

    private void publish(String topic, Object value, boolean retained) throws Exception {
        client.publish(topic, JSON.writeValueAsBytes(value), 1, retained);
    }

    private void write(Path file, Object value) throws Exception {
        Path temporary = Files.createTempFile(directory, ".job-", ".tmp");
        try {
            Files.write(temporary, JSON.writeValueAsBytes(value));
            try (var output = FileChannel.open(temporary, StandardOpenOption.WRITE)) { output.force(true); }
            Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally { Files.deleteIfExists(temporary); }
    }

    public void close() {
        closed = true;
        worker.shutdown();
        try {
            if (!worker.awaitTermination(65, TimeUnit.SECONDS)) {
                throw new IllegalStateException("MQTT worker is still executing; retry reload later");
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("MQTT shutdown interrupted", interrupted);
        }
        try {
            if (client.isConnected()) {
                client.publish(prefix + "/bridge/availability", JSON.writeValueAsBytes(Map.of("online", false)), 1, true);
                client.disconnect(1000);
            }
        } catch (Exception failure) {
            System.err.println("MQTT offline notification failed");
        }
        try { client.close(true); }
        catch (Exception failure) { System.err.println("MQTT client close failed"); }
        try { ownership.release(); channel.close(); }
        catch (Exception failure) { throw new IllegalStateException("Cannot release MQTT journal", failure); }
    }
}

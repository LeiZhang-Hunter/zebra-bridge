package com.nova.zebra;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Properties;

record Settings(String host, int port, int timeout, Map<String, Printer> printers) {
    record Printer(String host, int port) {}

    static Settings load(Path file) throws IOException {
        Properties values = new Properties();
        try (var input = Files.newInputStream(file)) {
            values.load(input);
        }
        return from(values);
    }

    static Settings from(Properties values) {
        Map<String, Printer> printers = new LinkedHashMap<>();
        for (String id : values.getProperty("printers", "").split(",")) {
            id = id.trim();
            if (id.isEmpty() && values.getProperty("printers", "").isBlank()) {
                continue;
            }
            if (!id.matches("[a-z0-9_-]{1,64}")) {
                throw new IllegalArgumentException("Invalid or missing printer ID");
            }
            String host = values.getProperty("printer." + id + ".host", "").trim();
            if (!validHost(host) || printers.containsKey(id)) {
                throw new IllegalArgumentException("Missing printer host or duplicate printer ID");
            }
            int port = integer(values, "printer." + id + ".port", 9100, 1, 65535);
            printers.put(id, new Printer(host, port));
        }
        return new Settings(
                values.getProperty("server.host", "127.0.0.1"),
                integer(values, "server.port", 18080, 1, 65535),
                integer(values, "printer.timeout-ms", 5000, 100, 60000),
                Map.copyOf(printers));
    }

    static boolean validHost(String host) {
        return host.length() <= 253 && host.matches("[A-Za-z0-9][A-Za-z0-9.:%_-]*|::[A-Fa-f0-9:]*");
    }

    private static int integer(Properties values, String key, int fallback, int min, int max) {
        int value = Integer.parseInt(values.getProperty(key, Integer.toString(fallback)));
        if (value < min || value > max) {
            throw new IllegalArgumentException("Out of range: " + key);
        }
        return value;
    }
}

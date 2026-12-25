package com.nova.zebra;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Arrays;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.stream.Collectors;

/** Owns persistent settings and swaps runtime snapshots only while printers are idle. */
final class ConfigurationStore {
    record Snapshot(Settings settings, PrinterService printers, String revision) {}

    private final Path file;
    private final ReentrantReadWriteLock lock = new ReentrantReadWriteLock(true);
    private byte[] savedBytes;
    private Snapshot snapshot;

    ConfigurationStore(Path path) throws IOException {
        file = path.toRealPath();
        savedBytes = Files.readAllBytes(file);
        var properties = new Properties();
        properties.load(new ByteArrayInputStream(savedBytes));
        var settings = Settings.from(properties);
        snapshot = new Snapshot(settings, new PrinterService(settings), UUID.randomUUID().toString());
    }

    Snapshot acquire() {
        lock.readLock().lock();
        return snapshot;
    }

    void release() {
        lock.readLock().unlock();
    }

    Object view() {
        var current = acquire();
        try {
            return describe(current);
        } finally {
            release();
        }
    }

    private Object describe(Snapshot current) {
        var settings = current.settings();
        var printers = settings.printers().entrySet().stream()
                .sorted(Map.Entry.comparingByKey())
                .map(entry -> Map.of("id", entry.getKey(), "host", entry.getValue().host(),
                        "port", entry.getValue().port()))
                .toList();
        return Map.of("revision", current.revision(), "timeoutMs", settings.timeout(), "printers", printers,
                "server", Map.of("host", settings.host(), "port", settings.port()));
    }

    Object save(String revision, int timeout, Map<String, Settings.Printer> printers) throws IOException {
        if (!lock.writeLock().tryLock()) {
            throw new Conflict("configuration_busy", "Printer operation is active; try saving again shortly");
        }
        try {
            if (!snapshot.revision().equals(revision) || !Arrays.equals(savedBytes, Files.readAllBytes(file))) {
                throw new Conflict("configuration_conflict", "Configuration changed; reload before saving");
            }
            var old = snapshot.settings();
            var settings = new Settings(old.host(), old.port(), timeout, Map.copyOf(printers));
            var next = new Snapshot(settings, new PrinterService(settings), UUID.randomUUID().toString());
            var properties = properties(settings);
            var output = new ByteArrayOutputStream();
            properties.store(output, "Zebra bridge configuration");
            byte[] bytes = output.toByteArray();
            persist(bytes);
            savedBytes = bytes;
            snapshot = next;
            return describe(next);
        } finally {
            lock.writeLock().unlock();
        }
    }

    private Properties properties(Settings settings) throws IOException {
        var properties = new Properties();
        properties.load(new ByteArrayInputStream(savedBytes));
        properties.keySet().removeIf(key -> key.toString().startsWith("printer.")
                && (key.toString().endsWith(".host") || key.toString().endsWith(".port")));
        properties.setProperty("printers", settings.printers().keySet().stream().sorted().collect(Collectors.joining(",")));
        properties.setProperty("printer.timeout-ms", Integer.toString(settings.timeout()));
        settings.printers().forEach((id, printer) -> {
            properties.setProperty("printer." + id + ".host", printer.host());
            properties.setProperty("printer." + id + ".port", Integer.toString(printer.port()));
        });
        return properties;
    }

    Object mqttView() throws IOException {
        lock.readLock().lock();
        try {
            var values = new Properties();
            values.load(new ByteArrayInputStream(savedBytes));
            return Map.of("username", values.getProperty("mqtt.username", ""),
                    "passwordConfigured", !values.getProperty("mqtt.password", "").isEmpty(),
                    "enabled", values.getProperty("mqtt.enabled", "false").equals("true"),
                    "broker", values.getProperty("mqtt.broker", "tcp://127.0.0.1:1883"),
                    "clientId", values.getProperty("mqtt.client-id", "zebra-bridge"),
                    "topicPrefix", values.getProperty("mqtt.topic-prefix", "nova/zebra"),
                    "intervalSeconds", Integer.parseInt(values.getProperty("mqtt.interval-seconds", "5")),
                    "revision", snapshot.revision());
        } finally { lock.readLock().unlock(); }
    }

    Object saveMqtt(String revision, Map<String, String> changes) throws IOException {
        if (!lock.writeLock().tryLock()) {
            throw new Conflict("configuration_busy", "Printer operation is active; retry shortly");
        }
        try {
            if (!snapshot.revision().equals(revision) || !Arrays.equals(savedBytes, Files.readAllBytes(file))) {
                throw new Conflict("configuration_conflict", "Configuration changed; reload before saving");
            }
            var values = new Properties();
            values.load(new ByteArrayInputStream(savedBytes));
            changes.forEach((key, value) -> {
                if (!key.equals("mqtt.password") || !value.isEmpty()) values.setProperty(key, value);
            });
            var output = new ByteArrayOutputStream();
            values.store(output, "Zebra bridge configuration");
            persist(output.toByteArray());
            savedBytes = output.toByteArray();
            snapshot = new Snapshot(snapshot.settings(), snapshot.printers(), UUID.randomUUID().toString());
            return Map.of("restartRequired", false);
        } finally { lock.writeLock().unlock(); }
    }

    private void persist(byte[] bytes) throws IOException {
        Path temporary = Files.createTempFile(file.getParent(), ".zebra-bridge-", ".tmp");
        try {
            Files.write(temporary, bytes);
            Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    static final class Conflict extends RuntimeException {
        final String code;

        Conflict(String code, String message) {
            super(message);
            this.code = code;
        }
    }
}

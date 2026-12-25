package com.nova.zebra;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Properties;

/** Serializes connection replacement; never starts a replacement before the old worker exits. */
final class MqttRuntime implements AutoCloseable {
    private final ConfigurationStore configurations;
    private final Path file;
    private MqttBridge bridge;

    MqttRuntime(ConfigurationStore configurations, Path file) {
        this.configurations = configurations;
        this.file = file;
    }

    synchronized Object save(String revision, Map<String, String> changes) throws Exception {
        Object result = configurations.saveMqtt(revision, changes);
        reload();
        return result;
    }

    synchronized void reload() throws Exception {
        if (bridge != null) {
            bridge.close();
            bridge = null;
        }
        var properties = new Properties();
        try (var input = Files.newInputStream(file)) {
            properties.load(input);
        }
        if (properties.getProperty("mqtt.enabled", "false").equals("true")) {
            bridge = new MqttBridge(configurations, properties, file.getParent());
            bridge.start();
        }
    }

    public synchronized void close() {
        if (bridge != null) {
            bridge.close();
            bridge = null;
        }
    }
}

package cn.wangwenzhu.autobackup;

import cn.wangwenzhu.autobackup.storage.StorageException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.HashMap;
import java.util.Map;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ConfigMap;
import run.halo.app.extension.Metadata;
import run.halo.app.extension.ReactiveExtensionClient;

/**
 * Reads and updates the base auto-backup configuration stored in the plugin ConfigMap
 * (key: "base"). Keeps full backwards compatibility with previously saved settings.yaml values.
 */
@Slf4j
@Service
public class BaseConfigService {

    public static final String PLUGIN_CONFIGMAP_NAME = "halo-plugin-auto-backup-configmap";
    public static final String GROUP_KEY = "base";

    private final ReactiveExtensionClient client;
    private final ObjectMapper objectMapper = new ObjectMapper()
        .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

    public BaseConfigService(ReactiveExtensionClient client) {
        this.client = client;
    }

    public static AutoBackupConfig defaultConfig() {
        AutoBackupConfig cfg = new AutoBackupConfig("DAY", 3, 5);
        cfg.setMaxUploadLogCount(200);
        return cfg;
    }

    public Mono<AutoBackupConfig> getConfig() {
        return client.fetch(ConfigMap.class, PLUGIN_CONFIGMAP_NAME)
            .mapNotNull(cm -> cm.getData() != null ? cm.getData().get(GROUP_KEY) : null)
            .mapNotNull(this::deserialize)
            .defaultIfEmpty(defaultConfig());
    }

    public Mono<AutoBackupConfig> updateConfig(AutoBackupConfig req) {
        if (req == null) {
            return Mono.error(StorageException.nonRetryable("INVALID_REQUEST", "基本设置不能为空"));
        }
        AutoBackupConfig normalized = normalize(req);
        String serialized = serialize(normalized);

        return client.fetch(ConfigMap.class, PLUGIN_CONFIGMAP_NAME)
            .flatMap(cm -> {
                Map<String, String> data = cm.getData() != null
                    ? new HashMap<>(cm.getData()) : new HashMap<>();
                data.put(GROUP_KEY, serialized);
                cm.setData(data);
                return client.update(cm).thenReturn(normalized);
            })
            .switchIfEmpty(Mono.defer(() -> {
                ConfigMap cm = new ConfigMap();
                Metadata metadata = new Metadata();
                metadata.setName(PLUGIN_CONFIGMAP_NAME);
                cm.setMetadata(metadata);
                cm.putDataItem(GROUP_KEY, serialized);
                return client.create(cm).thenReturn(normalized);
            }));
    }

    private AutoBackupConfig normalize(AutoBackupConfig req) {
        String unit = "HOUR".equalsIgnoreCase(req.getTimeUnit()) ? "HOUR" : "DAY";
        int interval = Math.min(Math.max(req.getInterval(), 1), 30);
        int maxBackupCount = Math.min(Math.max(req.getMaxBackupCount(), 1), 50);
        int maxUploadLogCount = req.getMaxUploadLogCount() > 0
            ? Math.min(Math.max(req.getMaxUploadLogCount(), 10), 5000) : 200;

        AutoBackupConfig normalized = new AutoBackupConfig(unit, interval, maxBackupCount);
        normalized.setMaxUploadLogCount(maxUploadLogCount);
        return normalized;
    }

    private AutoBackupConfig deserialize(String json) {
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            return normalize(objectMapper.readValue(json, AutoBackupConfig.class));
        } catch (Exception e) {
            log.warn("Failed to deserialize AutoBackupConfig: {}", e.getMessage());
            return null;
        }
    }

    private String serialize(AutoBackupConfig config) {
        try {
            return objectMapper.writeValueAsString(config);
        } catch (Exception e) {
            throw StorageException.nonRetryable("CONFIG_SERIALIZE_ERROR",
                "序列化基本设置失败: " + e.getMessage());
        }
    }
}

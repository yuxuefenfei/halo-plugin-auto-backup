package cn.wangwenzhu.autobackup.storage.baidu;

import cn.wangwenzhu.autobackup.storage.SecretMasker;
import cn.wangwenzhu.autobackup.storage.StorageException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ConfigMap;
import run.halo.app.extension.Metadata;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.extension.Secret;

/**
 * Persists Baidu Netdisk configuration in a dedicated Halo Secret isolated from
 * settings.yaml / base ConfigMap, ensuring secrets are protected and never overwritten
 * when base plugin settings are saved.
 */
@Slf4j
@Service
public class BaiduNetdiskConfigService {

    public static final String CONFIG_SECRET_NAME = "halo-plugin-auto-backup-baidu-config";
    public static final String LEGACY_CONFIGMAP_NAME = "halo-plugin-auto-backup-configmap";
    private static final String KEY_CONFIG_JSON = "config";

    private final ReactiveExtensionClient client;
    private final ObjectMapper objectMapper = new ObjectMapper()
        .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

    public BaiduNetdiskConfigService(ReactiveExtensionClient client) {
        this.client = client;
    }

    public record MaskedBaiduConfig(
        boolean enabled,
        String appKey,
        boolean hasSecretKey,
        String maskedSecretKey,
        String appName,
        String remoteDir,
        String retentionMode,
        int retentionCount,
        int retentionDays,
        boolean hasFallbackRefreshToken,
        String maskedFallbackRefreshToken
    ) {
    }

    public record UpdateBaiduConfigRequest(
        Boolean enabled,
        String appKey,
        String secretKey,
        Boolean clearSecretKey,
        String appName,
        String remoteDir,
        String retentionMode,
        Integer retentionCount,
        Integer retentionDays,
        String fallbackRefreshToken,
        Boolean clearFallbackRefreshToken
    ) {
    }

    public Mono<BaiduNetdiskConfig> getConfig() {
        return client.fetch(Secret.class, CONFIG_SECRET_NAME)
            .mapNotNull(this::parseFromSecret)
            .switchIfEmpty(Mono.defer(this::loadLegacyConfigFromConfigMap))
            .defaultIfEmpty(new BaiduNetdiskConfig());
    }

    public Mono<MaskedBaiduConfig> getMaskedConfig() {
        return getConfig().map(this::toMasked);
    }

    public Mono<MaskedBaiduConfig> updateConfig(UpdateBaiduConfigRequest req) {
        if (req == null) {
            return Mono.error(StorageException.nonRetryable("INVALID_REQUEST", "配置请求不能为空"));
        }
        return getConfig()
            .flatMap(existing -> {
                BaiduNetdiskConfig merged = mergeConfig(existing, req);
                String serialized = serializeConfig(merged);
                return client.fetch(Secret.class, CONFIG_SECRET_NAME)
                    .flatMap(secret -> {
                        populateSecret(secret, serialized);
                        return client.update(secret).thenReturn(merged);
                    })
                    .switchIfEmpty(Mono.defer(() -> {
                        Secret secret = new Secret();
                        Metadata metadata = new Metadata();
                        metadata.setName(CONFIG_SECRET_NAME);
                        secret.setMetadata(metadata);
                        secret.setType(Secret.SECRET_TYPE_OPAQUE);
                        populateSecret(secret, serialized);
                        return client.create(secret).thenReturn(merged);
                    }));
            })
            .map(this::toMasked);
    }

    private void populateSecret(Secret secret, String serializedJson) {
        Map<String, String> stringData = new HashMap<>();
        stringData.put(KEY_CONFIG_JSON, serializedJson);
        secret.setStringData(stringData);
        secret.setData(null);
    }

    private BaiduNetdiskConfig parseFromSecret(Secret secret) {
        String json = null;
        if (secret.getStringData() != null && secret.getStringData().containsKey(KEY_CONFIG_JSON)) {
            json = secret.getStringData().get(KEY_CONFIG_JSON);
        } else if (secret.getData() != null && secret.getData().containsKey(KEY_CONFIG_JSON)) {
            byte[] bytes = secret.getData().get(KEY_CONFIG_JSON);
            if (bytes != null) {
                json = new String(bytes, StandardCharsets.UTF_8);
            }
        }
        return deserializeConfig(json);
    }

    private Mono<BaiduNetdiskConfig> loadLegacyConfigFromConfigMap() {
        return client.fetch(ConfigMap.class, LEGACY_CONFIGMAP_NAME)
            .mapNotNull(cm -> cm.getData() != null
                ? deserializeConfig(cm.getData().get(BaiduNetdiskConfig.SETTINGS_GROUP)) : null);
    }

    private BaiduNetdiskConfig deserializeConfig(String json) {
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            return objectMapper.readValue(json, BaiduNetdiskConfig.class);
        } catch (Exception e) {
            log.warn("Failed to deserialize BaiduNetdiskConfig: {}", e.getMessage());
            return null;
        }
    }

    private BaiduNetdiskConfig mergeConfig(BaiduNetdiskConfig existing,
        UpdateBaiduConfigRequest req) {
        BaiduNetdiskConfig target = new BaiduNetdiskConfig();
        target.setEnabled(Boolean.TRUE.equals(req.enabled()));
        target.setAppKey(req.appKey() != null ? req.appKey().trim() : "");
        target.setAppName(req.appName() != null ? req.appName().trim() : "");
        target.setRemoteDir(req.remoteDir() != null ? req.remoteDir().trim() : "");

        String mode = req.retentionMode() != null ? req.retentionMode().trim().toUpperCase() : "NONE";
        if (!"COUNT".equals(mode) && !"DAYS".equals(mode)) {
            mode = "NONE";
        }
        target.setRetentionMode(mode);
        target.setRetentionCount(req.retentionCount() != null && req.retentionCount() > 0
            ? req.retentionCount() : 5);
        target.setRetentionDays(req.retentionDays() != null && req.retentionDays() > 0
            ? req.retentionDays() : 30);

        if (Boolean.TRUE.equals(req.clearSecretKey())) {
            target.setSecretKey("");
        } else if (req.secretKey() != null && !req.secretKey().isBlank()) {
            target.setSecretKey(req.secretKey().trim());
        } else {
            target.setSecretKey(existing.getSecretKey() != null ? existing.getSecretKey() : "");
        }

        if (Boolean.TRUE.equals(req.clearFallbackRefreshToken())) {
            target.setFallbackRefreshToken("");
        } else if (req.fallbackRefreshToken() != null && !req.fallbackRefreshToken().isBlank()) {
            target.setFallbackRefreshToken(req.fallbackRefreshToken().trim());
        } else {
            target.setFallbackRefreshToken(existing.getFallbackRefreshToken() != null
                ? existing.getFallbackRefreshToken() : "");
        }

        return target;
    }

    private MaskedBaiduConfig toMasked(BaiduNetdiskConfig cfg) {
        boolean hasSecret = cfg.getSecretKey() != null && !cfg.getSecretKey().isBlank();
        boolean hasFallback = cfg.getFallbackRefreshToken() != null
            && !cfg.getFallbackRefreshToken().isBlank();
        return new MaskedBaiduConfig(
            cfg.isEnabled(),
            cfg.getAppKey() != null ? cfg.getAppKey() : "",
            hasSecret,
            hasSecret ? SecretMasker.mask(cfg.getSecretKey()) : "",
            cfg.getAppName() != null ? cfg.getAppName() : "",
            cfg.getRemoteDir() != null ? cfg.getRemoteDir() : "",
            cfg.getRetentionMode() != null ? cfg.getRetentionMode() : "NONE",
            cfg.getRetentionCount() != null && cfg.getRetentionCount() > 0
                ? cfg.getRetentionCount() : 5,
            cfg.getRetentionDays() != null && cfg.getRetentionDays() > 0
                ? cfg.getRetentionDays() : 30,
            hasFallback,
            hasFallback ? SecretMasker.mask(cfg.getFallbackRefreshToken()) : ""
        );
    }

    private String serializeConfig(BaiduNetdiskConfig config) {
        try {
            return objectMapper.writeValueAsString(config);
        } catch (Exception e) {
            throw StorageException.nonRetryable("CONFIG_SERIALIZE_ERROR",
                "序列化百度网盘配置失败: " + e.getMessage());
        }
    }
}

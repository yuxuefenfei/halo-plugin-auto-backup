package cn.wangwenzhu.autobackup.storage.baidu;

import cn.wangwenzhu.autobackup.AutoBackupConfiguration;
import cn.wangwenzhu.autobackup.storage.SecretMasker;
import cn.wangwenzhu.autobackup.storage.StorageException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;
import run.halo.app.extension.Metadata;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.extension.Secret;

/**
 * 将百度网盘配置独立保存在 Halo Secret 中，与基本设置 ConfigMap 隔离。
 * 既避免 SecretKey 明文暴露在普通配置中，也防止保存基本设置时误覆盖云存储配置。
 */
@Slf4j
@Service
public class BaiduNetdiskConfigService {

    public static final String CONFIG_SECRET_NAME = "halo-plugin-auto-backup-baidu-config";
    public static final int MAX_RETENTION_COUNT = 1000;
    public static final int MAX_RETENTION_DAYS = 3650;
    private static final String KEY_CONFIG_JSON = "config";

    private final ReactiveExtensionClient client;
    private final ObjectMapper objectMapper;
    private final BaiduTokenStore tokenStore;

    @org.springframework.beans.factory.annotation.Autowired
    public BaiduNetdiskConfigService(
        ReactiveExtensionClient client,
        @Qualifier(AutoBackupConfiguration.OBJECT_MAPPER_BEAN) ObjectMapper objectMapper,
        BaiduTokenStore tokenStore) {
        this.client = client;
        this.objectMapper = objectMapper;
        this.tokenStore = tokenStore;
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
        int retentionDays
    ) {
    }

    /**
     * 布尔字段必须使用包装类型 Boolean：Halo 2.23（Spring Boot 4）底层 Jackson 3 默认拒绝将缺失字段映射到基本类型 boolean。
     */
    public record UpdateBaiduConfigRequest(
        Boolean enabled,
        String appKey,
        String secretKey,
        String appName,
        String remoteDir,
        String retentionMode,
        Integer retentionCount,
        Integer retentionDays
    ) {
    }

    public Mono<BaiduNetdiskConfig> getConfig() {
        return client.fetch(Secret.class, CONFIG_SECRET_NAME)
            .mapNotNull(this::parseFromSecret)
            .defaultIfEmpty(new BaiduNetdiskConfig());
    }

    public Mono<MaskedBaiduConfig> getMaskedConfig() {
        return getConfig().map(this::toMasked);
    }

    public Mono<MaskedBaiduConfig> updateConfig(UpdateBaiduConfigRequest req) {
        if (req == null) {
            return Mono.error(StorageException.nonRetryable("INVALID_REQUEST", "配置请求不能为空"));
        }
        return client.fetch(Secret.class, CONFIG_SECRET_NAME)
            .map(Optional::of)
            .defaultIfEmpty(Optional.empty())
            .flatMap(optSecret -> {
                BaiduNetdiskConfig existing = optSecret
                    .map(this::parseFromSecret)
                    .orElseGet(BaiduNetdiskConfig::new);
                BaiduNetdiskConfig merged = mergeConfig(existing, req);
                BaiduNetdiskConfig.validateAppName(merged.getAppName());
                BaiduNetdiskConfig.validateRemoteDir(merged.getRemoteDir());
                boolean appKeyChanged = isAppKeyChanged(existing.getAppKey(), merged.getAppKey());
                String serialized = serializeConfig(merged);
                Mono<BaiduNetdiskConfig> saveMono;
                if (optSecret.isPresent()) {
                    Secret secret = optSecret.get();
                    populateSecret(secret, serialized);
                    saveMono = client.update(secret).thenReturn(merged);
                } else {
                    Secret secret = new Secret();
                    Metadata metadata = new Metadata();
                    metadata.setName(CONFIG_SECRET_NAME);
                    secret.setMetadata(metadata);
                    secret.setType(Secret.SECRET_TYPE_OPAQUE);
                    populateSecret(secret, serialized);
                    saveMono = client.create(secret).thenReturn(merged);
                }
                return saveMono.flatMap(saved -> {
                    if (appKeyChanged && tokenStore != null) {
                        log.info("Baidu Netdisk AppKey changed, clearing existing OAuth token");
                        return tokenStore.clear().thenReturn(saved);
                    }
                    return Mono.just(saved);
                });
            })
            .map(this::toMasked);
    }

    private static boolean isAppKeyChanged(String previousAppKey, String newAppKey) {
        if (previousAppKey == null || previousAppKey.isBlank()) {
            return false;
        }
        String normalizedNew = newAppKey != null ? newAppKey.trim() : "";
        return !previousAppKey.trim().equals(normalizedNew);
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
            ? Math.min(req.retentionCount(), MAX_RETENTION_COUNT) : 5);
        target.setRetentionDays(req.retentionDays() != null && req.retentionDays() > 0
            ? Math.min(req.retentionDays(), MAX_RETENTION_DAYS) : 30);

        if (req.secretKey() != null && !req.secretKey().isBlank()) {
            target.setSecretKey(req.secretKey().trim());
        } else {
            target.setSecretKey(existing.getSecretKey() != null ? existing.getSecretKey() : "");
        }

        return target;
    }

    private MaskedBaiduConfig toMasked(BaiduNetdiskConfig cfg) {
        boolean hasSecret = cfg.getSecretKey() != null && !cfg.getSecretKey().isBlank();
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
                ? cfg.getRetentionDays() : 30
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

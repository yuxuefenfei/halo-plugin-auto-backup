package cn.wangwenzhu.autobackup.storage.baidu;

import cn.wangwenzhu.autobackup.storage.SecretMasker;
import cn.wangwenzhu.autobackup.storage.StorageException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.HashMap;
import java.util.Map;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ConfigMap;
import run.halo.app.extension.Metadata;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.plugin.ReactiveSettingFetcher;

/**
 * Reads and updates the baiduNetdisk configuration group in the plugin ConfigMap,
 * ensuring secretKey and fallbackRefreshToken are always masked in API responses.
 */
@Service
public class BaiduNetdiskConfigService {

    public static final String PLUGIN_CONFIGMAP_NAME = "halo-plugin-auto-backup-configmap";

    private final ReactiveExtensionClient client;
    private final ReactiveSettingFetcher settingFetcher;
    private final ObjectMapper objectMapper = new ObjectMapper();

    public BaiduNetdiskConfigService(
        ReactiveExtensionClient client,
        ReactiveSettingFetcher settingFetcher) {
        this.client = client;
        this.settingFetcher = settingFetcher;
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
        boolean enabled,
        String appKey,
        String secretKey,
        boolean clearSecretKey,
        String appName,
        String remoteDir,
        String retentionMode,
        Integer retentionCount,
        Integer retentionDays,
        String fallbackRefreshToken,
        boolean clearFallbackRefreshToken
    ) {
    }

    public Mono<MaskedBaiduConfig> getMaskedConfig() {
        return settingFetcher.fetch(BaiduNetdiskConfig.SETTINGS_GROUP, BaiduNetdiskConfig.class)
            .defaultIfEmpty(new BaiduNetdiskConfig())
            .map(this::toMasked);
    }

    public Mono<MaskedBaiduConfig> updateConfig(UpdateBaiduConfigRequest req) {
        if (req == null) {
            return Mono.error(StorageException.nonRetryable("INVALID_REQUEST", "配置请求不能为空"));
        }
        return settingFetcher.fetch(BaiduNetdiskConfig.SETTINGS_GROUP, BaiduNetdiskConfig.class)
            .defaultIfEmpty(new BaiduNetdiskConfig())
            .flatMap(existing -> {
                BaiduNetdiskConfig merged = mergeConfig(existing, req);
                String serialized = serializeConfig(merged);
                return client.fetch(ConfigMap.class, PLUGIN_CONFIGMAP_NAME)
                    .flatMap(cm -> {
                        Map<String, String> data = cm.getData() != null
                            ? new HashMap<>(cm.getData()) : new HashMap<>();
                        data.put(BaiduNetdiskConfig.SETTINGS_GROUP, serialized);
                        cm.setData(data);
                        return client.update(cm).thenReturn(merged);
                    })
                    .switchIfEmpty(Mono.defer(() -> {
                        ConfigMap cm = new ConfigMap();
                        Metadata metadata = new Metadata();
                        metadata.setName(PLUGIN_CONFIGMAP_NAME);
                        cm.setMetadata(metadata);
                        cm.putDataItem(BaiduNetdiskConfig.SETTINGS_GROUP, serialized);
                        return client.create(cm).thenReturn(merged);
                    }));
            })
            .map(this::toMasked);
    }

    private BaiduNetdiskConfig mergeConfig(BaiduNetdiskConfig existing,
        UpdateBaiduConfigRequest req) {
        BaiduNetdiskConfig target = new BaiduNetdiskConfig();
        target.setEnabled(req.enabled());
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

        if (req.clearSecretKey()) {
            target.setSecretKey("");
        } else if (req.secretKey() != null && !req.secretKey().isBlank()) {
            target.setSecretKey(req.secretKey().trim());
        } else {
            target.setSecretKey(existing.getSecretKey() != null ? existing.getSecretKey() : "");
        }

        if (req.clearFallbackRefreshToken()) {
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

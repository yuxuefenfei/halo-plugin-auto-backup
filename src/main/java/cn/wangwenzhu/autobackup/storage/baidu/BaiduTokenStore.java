package cn.wangwenzhu.autobackup.storage.baidu;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;
import run.halo.app.extension.Metadata;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.extension.Secret;

/**
 * 使用独立 Halo Secret 持久化百度网盘 OAuth 动态 Token，与静态配置 Secret 分开，避免保存配置时并发覆写刚续期的 Token。
 */
@Component
@RequiredArgsConstructor
public class BaiduTokenStore {

    public static final String SECRET_NAME = "halo-plugin-auto-backup-baidu-token";

    private static final String KEY_ACCESS_TOKEN = "accessToken";
    private static final String KEY_REFRESH_TOKEN = "refreshToken";
    private static final String KEY_EXPIRES_AT = "expiresAt";
    private static final String KEY_UPDATED_AT = "updatedAt";
    private static final String KEY_SCOPE = "scope";

    private final ReactiveExtensionClient client;


    public Mono<BaiduTokenState> load() {
        return client.fetch(Secret.class, SECRET_NAME)
            .mapNotNull(this::fromSecret);
    }

    public Mono<BaiduTokenState> save(BaiduTokenState state) {
        return client.fetch(Secret.class, SECRET_NAME)
            .flatMap(existing -> {
                populateSecret(existing, state);
                return client.update(existing).thenReturn(state);
            })
            .switchIfEmpty(Mono.defer(() -> {
                Secret secret = new Secret();
                Metadata metadata = new Metadata();
                metadata.setName(SECRET_NAME);
                secret.setMetadata(metadata);
                secret.setType(Secret.SECRET_TYPE_OPAQUE);
                populateSecret(secret, state);
                return client.create(secret).thenReturn(state);
            }));
    }

    /**
     * 清除已持久化的 OAuth Token Secret（例如切换 AppKey 时避免残留旧凭据）。
     */
    public Mono<Void> clear() {
        return client.fetch(Secret.class, SECRET_NAME)
            .flatMap(client::delete)
            .then();
    }

    private void populateSecret(Secret secret, BaiduTokenState state) {
        Map<String, String> stringData = new HashMap<>();
        if (state.accessToken() != null) {
            stringData.put(KEY_ACCESS_TOKEN, state.accessToken());
        }
        if (state.refreshToken() != null) {
            stringData.put(KEY_REFRESH_TOKEN, state.refreshToken());
        }
        if (state.expiresAt() != null) {
            stringData.put(KEY_EXPIRES_AT, state.expiresAt().toString());
        }
        if (state.updatedAt() != null) {
            stringData.put(KEY_UPDATED_AT, state.updatedAt().toString());
        }
        if (state.scope() != null) {
            stringData.put(KEY_SCOPE, state.scope());
        }
        secret.setStringData(stringData);
        secret.setData(null);
    }

    private BaiduTokenState fromSecret(Secret secret) {
        String accessToken = readField(secret, KEY_ACCESS_TOKEN);
        String refreshToken = readField(secret, KEY_REFRESH_TOKEN);
        if ((accessToken == null || accessToken.isBlank())
            && (refreshToken == null || refreshToken.isBlank())) {
            return null;
        }
        Instant expiresAt = parseInstant(readField(secret, KEY_EXPIRES_AT));
        Instant updatedAt = parseInstant(readField(secret, KEY_UPDATED_AT));
        String scope = readField(secret, KEY_SCOPE);
        return new BaiduTokenState(accessToken, refreshToken, expiresAt, updatedAt, scope);
    }

    private String readField(Secret secret, String key) {
        if (secret.getStringData() != null && secret.getStringData().containsKey(key)) {
            return secret.getStringData().get(key);
        }
        if (secret.getData() != null && secret.getData().containsKey(key)) {
            byte[] bytes = secret.getData().get(key);
            if (bytes != null) {
                return new String(bytes, StandardCharsets.UTF_8);
            }
        }
        return null;
    }

    private Instant parseInstant(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return Instant.parse(value);
        } catch (Exception ignored) {
            return null;
        }
    }
}

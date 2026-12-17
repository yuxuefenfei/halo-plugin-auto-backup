package cn.wangwenzhu.autobackup.storage.baidu;

import cn.wangwenzhu.autobackup.storage.SecretMasker;
import cn.wangwenzhu.autobackup.storage.StorageException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.function.Supplier;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.util.UriComponentsBuilder;
import reactor.core.publisher.Mono;

/**
 * Manages Baidu Netdisk OAuth 2.0 authorization (oob mode), proactive token renewal,
 * and concurrent-locked refresh to prevent refresh_token invalidation races.
 */
@Slf4j
@Service
public class BaiduOAuthService {

    public static final String DEFAULT_OPENAPI_BASE_URL = "https://openapi.baidu.com";
    private static final Duration REFRESH_AHEAD_WINDOW = Duration.ofMinutes(5);

    private final WebClient webClient;
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final BaiduTokenStore tokenStore;
    private final Supplier<Mono<BaiduNetdiskConfig>> configSupplier;
    private final String openApiBaseUrl;
    private final Clock clock;

    private final Object refreshLock = new Object();
    private Mono<BaiduTokenState> inFlightRefresh;

    @Autowired
    public BaiduOAuthService(
        BaiduTokenStore tokenStore,
        BaiduNetdiskConfigService configService) {
        this(WebClient.builder().build(), tokenStore, configService::getConfig,
            DEFAULT_OPENAPI_BASE_URL, Clock.systemUTC());
    }

    public BaiduOAuthService(
        WebClient webClient,
        BaiduTokenStore tokenStore,
        Supplier<Mono<BaiduNetdiskConfig>> configSupplier,
        String openApiBaseUrl,
        Clock clock) {
        this.webClient = webClient;
        this.tokenStore = tokenStore;
        this.configSupplier = configSupplier;
        this.openApiBaseUrl = openApiBaseUrl.replaceAll("/+$", "");
        this.clock = clock;
    }

    public record AuthStatus(
        boolean authorized,
        Instant expiresAt,
        Instant updatedAt,
        boolean hasFallbackRefreshToken,
        String maskedAccessToken
    ) {
    }

    public Mono<String> buildAuthorizeUrl(String appKeyOverride) {
        return resolveConfig()
            .map(config -> {
                String appKey = (appKeyOverride != null && !appKeyOverride.isBlank())
                    ? appKeyOverride.trim() : config.getAppKey();
                if (appKey == null || appKey.isBlank()) {
                    throw StorageException.nonRetryable("MISSING_APP_KEY",
                        "请先填写百度网盘开放平台 AppKey");
                }
                return openApiBaseUrl + "/oauth/2.0/authorize"
                    + "?response_type=code"
                    + "&client_id=" + URLEncoder.encode(appKey, StandardCharsets.UTF_8)
                    + "&redirect_uri=oob"
                    + "&scope=basic,netdisk";
            });
    }

    public Mono<AuthStatus> exchangeAuthorizationCode(String code) {
        if (code == null || code.isBlank()) {
            return Mono.error(StorageException.nonRetryable("MISSING_AUTH_CODE",
                "授权码不能为空"));
        }
        return resolveConfig()
            .flatMap(config -> {
                validateAppCredentials(config);
                String uri = UriComponentsBuilder.fromUriString(openApiBaseUrl + "/oauth/2.0/token")
                    .queryParam("grant_type", "authorization_code")
                    .queryParam("code", code.trim())
                    .queryParam("client_id", config.getAppKey().trim())
                    .queryParam("client_secret", config.getSecretKey().trim())
                    .queryParam("redirect_uri", "oob")
                    .build()
                    .toUriString();

                return requestTokenEndpoint(uri)
                    .flatMap(tokenStore::save)
                    .map(state -> toAuthStatus(state, config));
            });
    }

    public Mono<AuthStatus> getAuthStatus() {
        return resolveConfig()
            .flatMap(config -> tokenStore.load()
                .map(state -> toAuthStatus(state, config))
                .defaultIfEmpty(toAuthStatus(null, config)));
    }

    /**
     * Returns a valid access token, proactively refreshing if near expiration or missing
     * (using stored refresh_token or configured fallbackRefreshToken).
     */
    public Mono<String> getValidAccessToken() {
        return tokenStore.load()
            .flatMap(state -> {
                if (state.isValidAt(clock.instant(), REFRESH_AHEAD_WINDOW)) {
                    return Mono.just(state.getAccessToken());
                }
                return refreshAccessTokenLocked().map(BaiduTokenState::getAccessToken);
            })
            .switchIfEmpty(Mono.defer(() ->
                refreshAccessTokenLocked().map(BaiduTokenState::getAccessToken)));
    }

    /**
     * Forces a locked token refresh when Baidu API signals token expiration.
     * Concurrent callers share the exact same in-flight refresh HTTP request.
     */
    public Mono<BaiduTokenState> refreshAccessTokenLocked() {
        synchronized (refreshLock) {
            if (inFlightRefresh != null) {
                return inFlightRefresh;
            }
            Mono<BaiduTokenState> refreshMono = Mono.defer(this::performRefresh)
                .doFinally(signal -> {
                    synchronized (refreshLock) {
                        inFlightRefresh = null;
                    }
                })
                .cache();
            inFlightRefresh = refreshMono;
            return refreshMono;
        }
    }

    private Mono<BaiduTokenState> performRefresh() {
        return resolveConfig()
            .flatMap(config -> {
                validateAppCredentials(config);
                return tokenStore.load()
                    .map(state -> {
                        if (state.getRefreshToken() != null && !state.getRefreshToken().isBlank()) {
                            return state.getRefreshToken();
                        }
                        return config.getFallbackRefreshToken();
                    })
                    .defaultIfEmpty(config.getFallbackRefreshToken() != null
                        ? config.getFallbackRefreshToken() : "")
                    .flatMap(refreshToken -> {
                        if (refreshToken == null || refreshToken.isBlank()) {
                            return Mono.error(StorageException.nonRetryable("BAIDU_NOT_AUTHORIZED",
                                "百度网盘尚未完成 OAuth 授权，且未配置兜底 refresh_token"));
                        }
                        String uri = UriComponentsBuilder
                            .fromUriString(openApiBaseUrl + "/oauth/2.0/token")
                            .queryParam("grant_type", "refresh_token")
                            .queryParam("refresh_token", refreshToken.trim())
                            .queryParam("client_id", config.getAppKey().trim())
                            .queryParam("client_secret", config.getSecretKey().trim())
                            .build()
                            .toUriString();

                        log.info("Refreshing Baidu Netdisk OAuth access_token");
                        return requestTokenEndpoint(uri)
                            .flatMap(tokenStore::save);
                    });
            });
    }

    private Mono<BaiduTokenState> requestTokenEndpoint(String uri) {
        return webClient.get()
            .uri(uri)
            .exchangeToMono(response -> response.bodyToMono(String.class)
                .defaultIfEmpty("")
                .map(body -> {
                    int statusCode = response.statusCode().value();
                    JsonNode node = parseJsonIfPresent(body, statusCode);
                    if (node != null && node.has("error")) {
                        String err = node.path("error").asText("OAUTH_ERROR");
                        String desc = node.path("error_description").asText("百度 OAuth 授权请求失败");
                        throw StorageException.nonRetryable("BAIDU_OAUTH_" + err,
                            "百度 OAuth 失败: " + SecretMasker.sanitize(desc));
                    }
                    if (response.statusCode().is4xxClientError()) {
                        throw StorageException.nonRetryable("BAIDU_OAUTH_HTTP_" + statusCode,
                            "百度 OAuth 请求被拒绝 (HTTP " + statusCode + "): "
                                + SecretMasker.sanitize(body));
                    }
                    if (response.statusCode().is5xxServerError()) {
                        throw StorageException.retryable("BAIDU_OAUTH_HTTP_" + statusCode,
                            "百度 OAuth 服务暂时不可用 (HTTP " + statusCode + "): "
                                + SecretMasker.sanitize(body), null);
                    }
                    if (node == null) {
                        throw StorageException.nonRetryable("BAIDU_OAUTH_EMPTY_RESPONSE",
                            "百度 OAuth 返回空响应");
                    }
                    String accessToken = node.path("access_token").asText("");
                    String refreshToken = node.path("refresh_token").asText("");
                    long expiresIn = node.path("expires_in").asLong(0L);
                    String scope = node.path("scope").asText("");
                    if (accessToken.isBlank()) {
                        throw StorageException.nonRetryable("BAIDU_OAUTH_INVALID_RESPONSE",
                            "百度 OAuth 返回结果缺少 access_token");
                    }
                    Instant now = clock.instant();
                    Instant expiresAt = expiresIn > 0
                        ? now.plusSeconds(expiresIn)
                        : now.plus(Duration.ofDays(30));
                    return new BaiduTokenState(accessToken, refreshToken, expiresAt, now, scope);
                }))
            .onErrorMap(err -> {
                if (err instanceof StorageException) {
                    return err;
                }
                return StorageException.retryable("BAIDU_OAUTH_NETWORK_ERROR",
                    "请求百度 OAuth 接口异常: " + SecretMasker.sanitize(err.getMessage()), err);
            });
    }

    private JsonNode parseJsonIfPresent(String body, int statusCode) {
        if (body == null || body.isBlank()) {
            return null;
        }
        try {
            return objectMapper.readTree(body);
        } catch (Exception e) {
            if (statusCode >= 400 && statusCode < 500) {
                return null;
            }
            if (statusCode >= 500) {
                return null;
            }
            throw StorageException.nonRetryable("BAIDU_OAUTH_INVALID_JSON",
                "解析百度 OAuth 响应 JSON 失败: " + SecretMasker.sanitize(e.getMessage()));
        }
    }

    private Mono<BaiduNetdiskConfig> resolveConfig() {
        return configSupplier.get().defaultIfEmpty(new BaiduNetdiskConfig());
    }

    private void validateAppCredentials(BaiduNetdiskConfig config) {
        if (config.getAppKey() == null || config.getAppKey().isBlank()
            || config.getSecretKey() == null || config.getSecretKey().isBlank()) {
            throw StorageException.nonRetryable("BAIDU_MISSING_CREDENTIALS",
                "请先配置百度网盘 AppKey 与 SecretKey");
        }
    }

    private AuthStatus toAuthStatus(BaiduTokenState state, BaiduNetdiskConfig config) {
        boolean hasFallback = config.getFallbackRefreshToken() != null
            && !config.getFallbackRefreshToken().isBlank();
        if (state == null || state.getAccessToken() == null || state.getAccessToken().isBlank()) {
            return new AuthStatus(false, null, null, hasFallback, "");
        }
        return new AuthStatus(
            true,
            state.getExpiresAt(),
            state.getUpdatedAt(),
            hasFallback,
            SecretMasker.mask(state.getAccessToken())
        );
    }
}

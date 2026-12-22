package cn.wangwenzhu.autobackup.storage.baidu;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import cn.wangwenzhu.autobackup.AutoBackupConfiguration;
import cn.wangwenzhu.autobackup.storage.StorageException;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import reactor.test.StepVerifier;

class BaiduOAuthServiceTest {

    private MockWebServer mockServer;
    private BaiduTokenStore tokenStore;
    private BaiduOAuthService oauthService;
    private AtomicReference<BaiduTokenState> storedState;

    @BeforeEach
    void setUp() throws IOException {
        mockServer = new MockWebServer();
        mockServer.start();

        storedState = new AtomicReference<>();
        tokenStore = mock(BaiduTokenStore.class);
        when(tokenStore.load()).thenAnswer(inv -> {
            BaiduTokenState s = storedState.get();
            return s != null ? Mono.just(s) : Mono.empty();
        });
        when(tokenStore.save(any(BaiduTokenState.class))).thenAnswer(inv -> {
            BaiduTokenState s = inv.getArgument(0);
            storedState.set(s);
            return Mono.just(s);
        });

        BaiduNetdiskConfig cfg = new BaiduNetdiskConfig();
        cfg.setEnabled(true);
        cfg.setAppKey("test-app-key");
        cfg.setSecretKey("test-secret-key");
        cfg.setAppName("halo-auto-backup");

        Clock fixedClock = Clock.fixed(Instant.parse("2026-12-16T08:00:00Z"), ZoneOffset.UTC);
        oauthService = new BaiduOAuthService(
            WebClient.builder().build(),
            new AutoBackupConfiguration().autoBackupObjectMapper(),
            tokenStore,
            () -> Mono.just(cfg),
            mockServer.url("").toString(),
            fixedClock
        );
    }

    @AfterEach
    void tearDown() throws IOException {
        mockServer.shutdown();
    }

    @Test
    void concurrentRefreshAccessTokenLocked_sendsOnlyOneHttpRequest() {
        storedState.set(new BaiduTokenState(
            "expired-access",
            "old-refresh-token",
            Instant.parse("2026-12-16T07:00:00Z"),
            Instant.parse("2026-11-16T07:00:00Z"),
            "basic,netdisk"
        ));

        mockServer.enqueue(new MockResponse()
            .setBodyDelay(150, TimeUnit.MILLISECONDS)
            .addHeader("Content-Type", "application/json")
            .setBody("{\"access_token\":\"new-access-999\",\"refresh_token\":\"new-refresh-999\","
                + "\"expires_in\":2592000,\"scope\":\"basic,netdisk\"}"));

        List<String> tokens = Flux.range(0, 5)
            .flatMap(i -> oauthService.refreshAccessTokenLocked()
                .map(BaiduTokenState::accessToken)
                .subscribeOn(Schedulers.parallel()))
            .collectList()
            .block();

        assertThat(tokens).hasSize(5).containsOnly("new-access-999");
        assertThat(mockServer.getRequestCount()).isEqualTo(1);
        assertThat(storedState.get().refreshToken()).isEqualTo("new-refresh-999");
    }

    @Test
    void exchangeAuthorizationCode_persistsTokenAndReturnsMaskedStatus() {
        mockServer.enqueue(new MockResponse()
            .addHeader("Content-Type", "application/json")
            .setBody("{\"access_token\":\"secret-access-token-123456\",\"refresh_token\":\"rt-1\","
                + "\"expires_in\":3600,\"scope\":\"basic,netdisk\"}"));

        StepVerifier.create(oauthService.exchangeAuthorizationCode("code-abc"))
            .assertNext(status -> {
                assertThat(status.authorized()).isTrue();
                assertThat(status.maskedAccessToken()).doesNotContain("secret-access-token-123456");
                assertThat(status.maskedAccessToken()).contains("****");
                assertThat(status.expiresAt()).isEqualTo(Instant.parse("2026-12-16T09:00:00Z"));
            })
            .verifyComplete();
    }

    @Test
    void exchangeAuthorizationCode_surfacesBaiduErrorOnHttp400AsNonRetryable() {
        mockServer.enqueue(new MockResponse()
            .setResponseCode(400)
            .addHeader("Content-Type", "application/json")
            .setBody("""
                {"error":"invalid_grant","error_description":"authorization code expired"}
                """));

        StepVerifier.create(oauthService.exchangeAuthorizationCode("expired-code"))
            .expectErrorSatisfies(err -> {
                assertThat(err).isInstanceOf(StorageException.class);
                StorageException se = (StorageException) err;
                assertThat(se.isRetryable()).isFalse();
                assertThat(se.getErrorCode()).isEqualTo("BAIDU_OAUTH_invalid_grant");
                assertThat(se.getMessage()).contains("authorization code expired");
            })
            .verify();
    }

    @Test
    void exchangeAuthorizationCode_encodesSpecialCharactersInQueryParams() throws Exception {
        mockServer.enqueue(new MockResponse()
            .addHeader("Content-Type", "application/json")
            .setBody("{\"access_token\":\"at-special\",\"refresh_token\":\"rt-special\","
                + "\"expires_in\":3600,\"scope\":\"basic,netdisk\"}"));

        StepVerifier.create(oauthService.exchangeAuthorizationCode("code+a/b=c&d"))
            .assertNext(status -> assertThat(status.authorized()).isTrue())
            .verifyComplete();

        var recorded = mockServer.takeRequest();
        assertThat(recorded.getPath()).contains("code=code%2Ba%2Fb%3Dc%26d");
    }

    @Test
    void refreshAccessTokenLocked_preservesExistingRefreshTokenWhenResponseOmitsIt() {
        storedState.set(new BaiduTokenState(
            "expired-access",
            "existing-refresh-token",
            Instant.parse("2026-12-16T07:00:00Z"),
            Instant.parse("2026-11-16T07:00:00Z"),
            "basic,netdisk"
        ));

        mockServer.enqueue(new MockResponse()
            .addHeader("Content-Type", "application/json")
            .setBody("{\"access_token\":\"new-access-only\",\"expires_in\":3600,\"scope\":\"basic,netdisk\"}"));

        BaiduTokenState refreshed = oauthService.refreshAccessTokenLocked().block();

        assertThat(refreshed).isNotNull();
        assertThat(refreshed.accessToken()).isEqualTo("new-access-only");
        assertThat(refreshed.refreshToken()).isEqualTo("existing-refresh-token");
        assertThat(storedState.get().refreshToken()).isEqualTo("existing-refresh-token");
    }
}

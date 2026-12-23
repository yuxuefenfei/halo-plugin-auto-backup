package cn.wangwenzhu.autobackup.storage.baidu;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import cn.wangwenzhu.autobackup.storage.RemoteBackupFile;
import cn.wangwenzhu.autobackup.storage.StorageException;
import cn.wangwenzhu.autobackup.storage.UploadRequest;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

class BaiduNetdiskStorageProviderTest {

    private BaiduNetdiskClient netdiskClient;
    private BaiduOAuthService oauthService;
    private BaiduNetdiskConfigService configService;
    private BaiduNetdiskStorageProvider provider;

    @BeforeEach
    void setUp() {
        netdiskClient = mock(BaiduNetdiskClient.class);
        oauthService = mock(BaiduOAuthService.class);
        configService = mock(BaiduNetdiskConfigService.class);
        provider = new BaiduNetdiskStorageProvider(netdiskClient, oauthService, configService);
    }

    @Test
    void testConnection_refreshesTokenOnceOnTokenExpiredAndReturnsSummary() {
        BaiduNetdiskConfig cfg = validConfig();
        when(configService.getConfig()).thenReturn(Mono.just(cfg));
        when(oauthService.getValidAccessToken()).thenReturn(Mono.just("old"));
        when(oauthService.refreshAccessTokenLocked()).thenReturn(Mono.just(new BaiduTokenState(
            "fresh", "rt", Instant.now().plusSeconds(3600), Instant.now(), "basic,netdisk")));

        when(netdiskClient.getUserInfo("old"))
            .thenReturn(Mono.error(StorageException.tokenExpired("BAIDU_111", "expired")));
        when(netdiskClient.getUserInfo("fresh"))
            .thenReturn(Mono.just(new BaiduNetdiskClient.UserInfo("baidu-u", "netdisk-u", 1)));
        when(netdiskClient.listFiles("fresh", "/apps/demo/halo-backups"))
            .thenReturn(Mono.just(List.of(
                new RemoteBackupFile("a.zip", "/apps/demo/halo-backups/a.zip", 10L, Instant.now()))));

        StepVerifier.create(provider.testConnection())
            .assertNext(res -> {
                assertThat(res.success()).isTrue();
                assertThat(res.accountInfo()).isEqualTo("netdisk-u");
                assertThat(res.remoteDirectory()).isEqualTo("/apps/demo/halo-backups");
                assertThat(res.message()).contains("1 个文件");
            })
            .verifyComplete();

        verify(oauthService, times(1)).refreshAccessTokenLocked();
    }

    @Test
    void testConnection_sanitizesSensitiveErrorMessage() {
        when(configService.getConfig()).thenReturn(Mono.just(validConfig()));
        when(oauthService.getValidAccessToken())
            .thenReturn(Mono.error(new RuntimeException("auth failed access_token=topsecret123")));

        StepVerifier.create(provider.testConnection())
            .assertNext(res -> {
                assertThat(res.success()).isFalse();
                assertThat(res.message()).doesNotContain("topsecret123");
            })
            .verifyComplete();
    }

    @Test
    void upload_rejectsInvalidAppNameConfig() {
        BaiduNetdiskConfig cfg = validConfig();
        cfg.setAppName("../evil");
        when(configService.getConfig()).thenReturn(Mono.just(cfg));

        UploadRequest req = new UploadRequest(Path.of("a.zip"), "a.zip", null);

        StepVerifier.create(provider.upload(req))
            .expectErrorSatisfies(err -> {
                assertThat(err).isInstanceOf(StorageException.class);
                assertThat(((StorageException) err).getErrorCode())
                    .isEqualTo("BAIDU_INVALID_CONFIG");
            })
            .verify();
    }

    private static BaiduNetdiskConfig validConfig() {
        BaiduNetdiskConfig cfg = new BaiduNetdiskConfig();
        cfg.setEnabled(true);
        cfg.setAppKey("k1");
        cfg.setSecretKey("s1");
        cfg.setAppName("demo");
        cfg.setRemoteDir("halo-backups");
        return cfg;
    }
}

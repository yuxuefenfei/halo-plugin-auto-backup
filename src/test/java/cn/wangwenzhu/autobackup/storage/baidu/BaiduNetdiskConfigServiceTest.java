package cn.wangwenzhu.autobackup.storage.baidu;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import cn.wangwenzhu.autobackup.AutoBackupConfiguration;
import java.util.Map;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;
import run.halo.app.extension.Metadata;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.extension.Secret;
import tools.jackson.databind.json.JsonMapper;

class BaiduNetdiskConfigServiceTest {

    @Test
    void shouldDeserializeMinimalPayloadWithJackson3AndSaveEmptyConfig() {
        String payload = """
            {
              "enabled": false,
              "appKey": "",
              "appName": "",
              "remoteDir": "halo-backups",
              "retentionMode": "NONE",
              "retentionCount": 5,
              "retentionDays": 30
            }
            """;

        JsonMapper jackson3 = JsonMapper.builder().build();
        BaiduNetdiskConfigService.UpdateBaiduConfigRequest req =
            jackson3.readValue(payload, BaiduNetdiskConfigService.UpdateBaiduConfigRequest.class);

        assertThat(req.enabled()).isFalse();

        ReactiveExtensionClient client = mock(ReactiveExtensionClient.class);
        BaiduTokenStore tokenStore = mock(BaiduTokenStore.class);
        when(client.fetch(eq(Secret.class), eq(BaiduNetdiskConfigService.CONFIG_SECRET_NAME)))
            .thenReturn(Mono.empty());
        when(client.create(any(Secret.class)))
            .thenAnswer(inv -> Mono.just(inv.getArgument(0)));

        BaiduNetdiskConfigService service = new BaiduNetdiskConfigService(
            client, new AutoBackupConfiguration().autoBackupObjectMapper(), tokenStore);
        BaiduNetdiskConfigService.MaskedBaiduConfig saved = service.updateConfig(req).block();

        assertThat(saved).isNotNull();
        assertThat(saved.enabled()).isFalse();
        assertThat(saved.remoteDir()).isEqualTo("halo-backups");
        assertThat(saved.hasSecretKey()).isFalse();
        verify(tokenStore, never()).clear();
    }

    @Test
    void shouldRejectParentDirectoryTraversalInRemoteDir() {
        BaiduNetdiskConfig config = new BaiduNetdiskConfig();
        config.setAppName("Halo");
        config.setRemoteDir("backups/../../secret");

        assertThatThrownBy(config::buildRemoteBaseDir)
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("..");
    }

    @Test
    void updateConfig_rejectsTraversalRemoteDirBeforeSaving() {
        ReactiveExtensionClient client = mock(ReactiveExtensionClient.class);
        BaiduTokenStore tokenStore = mock(BaiduTokenStore.class);
        when(client.fetch(eq(Secret.class), eq(BaiduNetdiskConfigService.CONFIG_SECRET_NAME)))
            .thenReturn(Mono.empty());

        BaiduNetdiskConfigService service = new BaiduNetdiskConfigService(
            client, new AutoBackupConfiguration().autoBackupObjectMapper(), tokenStore);
        BaiduNetdiskConfigService.UpdateBaiduConfigRequest req =
            new BaiduNetdiskConfigService.UpdateBaiduConfigRequest(
                false, "key-1", "sec-1", "Halo", "backups/../evil", "NONE", 5, 30);

        assertThatThrownBy(() -> service.updateConfig(req).block())
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("..");

        verify(client, never()).create(any());
        verify(client, never()).update(any());
        verify(tokenStore, never()).clear();
    }

    @Test
    void updateConfig_clearsOldTokenWhenNonEmptyAppKeyChanges() {
        ReactiveExtensionClient client = mock(ReactiveExtensionClient.class);
        BaiduTokenStore tokenStore = mock(BaiduTokenStore.class);
        when(tokenStore.clear()).thenReturn(Mono.empty());

        Secret existingSecret = new Secret();
        Metadata meta = new Metadata();
        meta.setName(BaiduNetdiskConfigService.CONFIG_SECRET_NAME);
        existingSecret.setMetadata(meta);
        existingSecret.setStringData(Map.of("config",
            "{\"enabled\":true,\"appKey\":\"old-key\",\"secretKey\":\"old-sec\",\"appName\":\"Halo\",\"remoteDir\":\"halo-backups\"}"));

        when(client.fetch(eq(Secret.class), eq(BaiduNetdiskConfigService.CONFIG_SECRET_NAME)))
            .thenReturn(Mono.just(existingSecret));
        when(client.update(any(Secret.class)))
            .thenAnswer(inv -> Mono.just(inv.getArgument(0)));

        BaiduNetdiskConfigService service = new BaiduNetdiskConfigService(
            client, new AutoBackupConfiguration().autoBackupObjectMapper(), tokenStore);
        BaiduNetdiskConfigService.UpdateBaiduConfigRequest req =
            new BaiduNetdiskConfigService.UpdateBaiduConfigRequest(
                true, "new-key", null, "Halo", "halo-backups", "NONE", 5, 30);

        BaiduNetdiskConfigService.MaskedBaiduConfig saved = service.updateConfig(req).block();

        assertThat(saved).isNotNull();
        assertThat(saved.appKey()).isEqualTo("new-key");
        verify(tokenStore).clear();
    }

    @Test
    void updateConfig_rejectsInvalidPathCharactersInAppName() {
        ReactiveExtensionClient client = mock(ReactiveExtensionClient.class);
        BaiduTokenStore tokenStore = mock(BaiduTokenStore.class);
        when(client.fetch(eq(Secret.class), eq(BaiduNetdiskConfigService.CONFIG_SECRET_NAME)))
            .thenReturn(Mono.empty());

        BaiduNetdiskConfigService service = new BaiduNetdiskConfigService(
            client, new AutoBackupConfiguration().autoBackupObjectMapper(), tokenStore);
        BaiduNetdiskConfigService.UpdateBaiduConfigRequest req =
            new BaiduNetdiskConfigService.UpdateBaiduConfigRequest(
                false, "key-1", "sec-1", "halo/../evil", "halo-backups", "NONE", 5, 30);

        assertThatThrownBy(() -> service.updateConfig(req).block())
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("appName");

        verify(client, never()).create(any());
        verify(client, never()).update(any());
    }

    @Test
    void updateConfig_clampsRetentionCountAndDaysUpperBounds() {
        ReactiveExtensionClient client = mock(ReactiveExtensionClient.class);
        BaiduTokenStore tokenStore = mock(BaiduTokenStore.class);
        when(client.fetch(eq(Secret.class), eq(BaiduNetdiskConfigService.CONFIG_SECRET_NAME)))
            .thenReturn(Mono.empty());
        when(client.create(any(Secret.class)))
            .thenAnswer(inv -> Mono.just(inv.getArgument(0)));

        BaiduNetdiskConfigService service = new BaiduNetdiskConfigService(
            client, new AutoBackupConfiguration().autoBackupObjectMapper(), tokenStore);
        BaiduNetdiskConfigService.UpdateBaiduConfigRequest req =
            new BaiduNetdiskConfigService.UpdateBaiduConfigRequest(
                false, "key-1", "sec-1", "Halo", "halo-backups", "COUNT", 99999, 99999);

        BaiduNetdiskConfigService.MaskedBaiduConfig saved = service.updateConfig(req).block();

        assertThat(saved).isNotNull();
        assertThat(saved.retentionCount()).isEqualTo(1000);
        assertThat(saved.retentionDays()).isEqualTo(3650);
    }
}

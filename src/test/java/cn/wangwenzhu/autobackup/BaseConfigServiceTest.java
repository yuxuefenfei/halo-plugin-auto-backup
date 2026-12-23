package cn.wangwenzhu.autobackup;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;
import run.halo.app.extension.ConfigMap;
import run.halo.app.extension.Metadata;
import run.halo.app.extension.ReactiveExtensionClient;

class BaseConfigServiceTest {

    private ReactiveExtensionClient client;
    private BaseConfigService service;

    @BeforeEach
    void setUp() {
        client = mock(ReactiveExtensionClient.class);
        service = new BaseConfigService(
            client, new AutoBackupConfiguration().autoBackupObjectMapper());
    }

    @Test
    void getConfig_returnsDefaultWhenConfigMapMissing() {
        when(client.fetch(eq(ConfigMap.class), eq(BaseConfigService.PLUGIN_CONFIGMAP_NAME)))
            .thenReturn(Mono.empty());

        StepVerifier.create(service.getConfig())
            .assertNext(cfg -> {
                assertThat(cfg.getTimeUnit()).isEqualTo("DAY");
                assertThat(cfg.getInterval()).isEqualTo(3);
                assertThat(cfg.getMaxBackupCount()).isEqualTo(5);
                assertThat(cfg.getMaxUploadLogCount()).isEqualTo(200);
            })
            .verifyComplete();
    }

    @Test
    void updateConfig_clampsOutOfRangeValuesAndNormalizesUnit() {
        when(client.fetch(eq(ConfigMap.class), eq(BaseConfigService.PLUGIN_CONFIGMAP_NAME)))
            .thenReturn(Mono.empty());
        when(client.create(any(ConfigMap.class)))
            .thenAnswer(inv -> Mono.just(inv.getArgument(0)));

        AutoBackupConfig req = new AutoBackupConfig("hour", 99, 999);
        req.setMaxUploadLogCount(5);

        StepVerifier.create(service.updateConfig(req))
            .assertNext(saved -> {
                assertThat(saved.getTimeUnit()).isEqualTo("HOUR");
                assertThat(saved.getInterval()).isEqualTo(30);
                assertThat(saved.getMaxBackupCount()).isEqualTo(50);
                assertThat(saved.getMaxUploadLogCount()).isEqualTo(10);
            })
            .verifyComplete();
    }

    @Test
    void updateConfig_preservesExistingConfigMapKeys() {
        ConfigMap existing = new ConfigMap();
        Metadata meta = new Metadata();
        meta.setName(BaseConfigService.PLUGIN_CONFIGMAP_NAME);
        existing.setMetadata(meta);
        existing.setData(new HashMap<>(Map.of("other", "keep")));

        when(client.fetch(eq(ConfigMap.class), eq(BaseConfigService.PLUGIN_CONFIGMAP_NAME)))
            .thenReturn(Mono.just(existing));
        when(client.update(any(ConfigMap.class)))
            .thenAnswer(inv -> Mono.just(inv.getArgument(0)));

        AutoBackupConfig req = new AutoBackupConfig("DAY", 7, 10);
        req.setMaxUploadLogCount(300);

        service.updateConfig(req).block();

        ArgumentCaptor<ConfigMap> captor = ArgumentCaptor.forClass(ConfigMap.class);
        verify(client).update(captor.capture());
        assertThat(captor.getValue().getData())
            .containsEntry("other", "keep")
            .containsKey(BaseConfigService.GROUP_KEY);
    }
}

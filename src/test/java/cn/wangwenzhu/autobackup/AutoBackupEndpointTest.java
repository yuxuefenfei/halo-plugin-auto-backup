package cn.wangwenzhu.autobackup;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import cn.wangwenzhu.autobackup.log.UploadLogService;
import cn.wangwenzhu.autobackup.storage.BackupUploadOrchestrator;
import cn.wangwenzhu.autobackup.storage.UploadProgressHub;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.WebTestClient;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import run.halo.app.infra.BackupRootGetter;

class AutoBackupEndpointTest {

    @Test
    void updateBaseConfig_reschedulesTaskOffNonBlockingThread() {
        BaseConfigService baseConfigService = mock(BaseConfigService.class);
        UploadLogService uploadLogService = mock(UploadLogService.class);
        BackupUploadOrchestrator orchestrator = mock(BackupUploadOrchestrator.class);
        UploadProgressHub progressHub = new UploadProgressHub();
        BackupRootGetter backupRootGetter = mock(BackupRootGetter.class);
        AutoBackupTask autoBackupTask = mock(AutoBackupTask.class);

        AutoBackupConfig updatedConfig = new AutoBackupConfig("DAY", 3, 5);
        updatedConfig.setMaxUploadLogCount(200);
        when(baseConfigService.updateConfig(any(AutoBackupConfig.class)))
            .thenReturn(Mono.just(updatedConfig).publishOn(Schedulers.parallel()));

        AtomicBoolean nonBlockingThread = new AtomicBoolean(true);
        doAnswer(inv -> {
            nonBlockingThread.set(Schedulers.isInNonBlockingThread());
            return null;
        }).when(autoBackupTask).rescheduleTask(false);

        AutoBackupEndpoint endpoint = new AutoBackupEndpoint(
            baseConfigService, uploadLogService, orchestrator, progressHub,
            backupRootGetter, autoBackupTask);

        WebTestClient webTestClient = WebTestClient.bindToRouterFunction(endpoint.endpoint()).build();

        webTestClient.put()
            .uri("/base-config")
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue(updatedConfig)
            .exchange()
            .expectStatus().isOk()
            .expectBody()
            .jsonPath("$.timeUnit").isEqualTo("DAY")
            .jsonPath("$.interval").isEqualTo(3);

        verify(autoBackupTask).rescheduleTask(false);
        assertThat(nonBlockingThread.get()).isFalse();
    }
}

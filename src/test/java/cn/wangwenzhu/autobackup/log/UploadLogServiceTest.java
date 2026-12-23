package cn.wangwenzhu.autobackup.log;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import cn.wangwenzhu.autobackup.storage.StorageChannelType;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.data.domain.Sort;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.Metadata;
import run.halo.app.extension.ReactiveExtensionClient;

class UploadLogServiceTest {

    private ReactiveExtensionClient client;
    private UploadLogService service;

    @BeforeEach
    void setUp() {
        client = mock(ReactiveExtensionClient.class);
        service = new UploadLogService(client);
    }

    @Test
    void createAndUpdateLog_sanitizesSensitiveErrorMessage() {
        BackupUploadLog created = new BackupUploadLog();
        Metadata meta = new Metadata();
        meta.setName("upload-log-1");
        created.setMetadata(meta);

        when(client.create(any(BackupUploadLog.class))).thenAnswer(inv -> Mono.just(inv.getArgument(0)));
        when(client.fetch(BackupUploadLog.class, "upload-log-1")).thenReturn(Mono.just(created));
        when(client.update(any(BackupUploadLog.class))).thenAnswer(inv -> Mono.just(inv.getArgument(0)));

        StepVerifier.create(service.createLog("batch-1", "backup-1", "halo-backup-1.zip",
                1024L, StorageChannelType.BAIDU_NETDISK))
            .assertNext(rec -> {
                assertThat(rec.getSpec().getStatus()).isEqualTo(UploadStatus.PENDING);
                assertThat(rec.getSpec().getChannel()).isEqualTo(StorageChannelType.BAIDU_NETDISK);
            })
            .verifyComplete();

        StepVerifier.create(service.updateLog("upload-log-1", spec -> {
            spec.setStatus(UploadStatus.FAILED);
            spec.setErrorMessage("Failed with access_token=topsecret123&refresh_token=rf999");
        }))
            .assertNext(rec -> {
                assertThat(rec.getSpec().getErrorMessage()).doesNotContain("topsecret123");
                assertThat(rec.getSpec().getErrorMessage()).doesNotContain("rf999");
                assertThat(rec.getSpec().getErrorMessage()).contains("access_token=***");
            })
            .verifyComplete();
    }

    @Test
    void trimLogsIfNeeded_deletesOldestRecordsBeyondMaxLimit() {
        BackupUploadLog newest = logWithName("log-1", Instant.now());
        BackupUploadLog middle = logWithName("log-2", Instant.now().minusSeconds(60));
        BackupUploadLog oldest1 = logWithName("log-3", Instant.now().minusSeconds(120));
        BackupUploadLog oldest2 = logWithName("log-4", Instant.now().minusSeconds(180));

        when(client.listAll(eq(BackupUploadLog.class), any(ListOptions.class), any(Sort.class)))
            .thenReturn(Flux.just(newest, middle, oldest1, oldest2));
        when(client.delete(any(BackupUploadLog.class))).thenReturn(Mono.empty());

        StepVerifier.create(service.trimLogsIfNeeded(2))
            .expectNext(2)
            .verifyComplete();

        verify(client, times(1)).delete(oldest1);
        verify(client, times(1)).delete(oldest2);
        verify(client, times(0)).delete(newest);
        verify(client, times(0)).delete(middle);
    }

    @Test
    void trimLogsIfNeeded_skipsPendingAndUploadingRecords() {
        BackupUploadLog newest = logWithName("log-1", Instant.now());
        newest.getSpec().setStatus(UploadStatus.SUCCESS);
        BackupUploadLog oldPending = logWithName("log-pending", Instant.now().minusSeconds(60));
        oldPending.getSpec().setStatus(UploadStatus.PENDING);
        BackupUploadLog oldUploading = logWithName("log-uploading", Instant.now().minusSeconds(120));
        oldUploading.getSpec().setStatus(UploadStatus.UPLOADING);
        BackupUploadLog oldFailed = logWithName("log-failed", Instant.now().minusSeconds(180));
        oldFailed.getSpec().setStatus(UploadStatus.FAILED);

        when(client.listAll(eq(BackupUploadLog.class), any(ListOptions.class), any(Sort.class)))
            .thenReturn(Flux.just(newest, oldPending, oldUploading, oldFailed));
        when(client.delete(any(BackupUploadLog.class))).thenReturn(Mono.empty());

        StepVerifier.create(service.trimLogsIfNeeded(1))
            .expectNext(1)
            .verifyComplete();

        verify(client, times(1)).delete(oldFailed);
        verify(client, times(0)).delete(oldPending);
        verify(client, times(0)).delete(oldUploading);
    }

    @Test
    void updateLog_retriesOnOptimisticLockingFailure() {
        BackupUploadLog firstRead = logWithName("log-race", Instant.now());
        BackupUploadLog secondRead = logWithName("log-race", Instant.now());
        when(client.fetch(BackupUploadLog.class, "log-race"))
            .thenReturn(Mono.just(firstRead), Mono.just(secondRead));
        when(client.update(any(BackupUploadLog.class)))
            .thenReturn(Mono.error(new OptimisticLockingFailureException("version conflict")))
            .thenAnswer(inv -> Mono.just(inv.getArgument(0)));

        StepVerifier.create(service.updateLog("log-race", spec -> spec.setStatus(UploadStatus.SUCCESS)))
            .assertNext(updated -> assertThat(updated.getSpec().getStatus())
                .isEqualTo(UploadStatus.SUCCESS))
            .verifyComplete();

        verify(client, times(2)).fetch(BackupUploadLog.class, "log-race");
        verify(client, times(2)).update(any(BackupUploadLog.class));
    }

    private static BackupUploadLog logWithName(String name, Instant startedAt) {
        BackupUploadLog rec = new BackupUploadLog();
        Metadata meta = new Metadata();
        meta.setName(name);
        rec.setMetadata(meta);
        rec.getSpec().setStartedAt(startedAt);
        return rec;
    }
}

package cn.wangwenzhu.autobackup.storage;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import cn.wangwenzhu.autobackup.log.BackupUploadLog;
import cn.wangwenzhu.autobackup.log.UploadLogService;
import cn.wangwenzhu.autobackup.log.UploadStatus;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.Supplier;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;
import run.halo.app.extension.Metadata;
import run.halo.app.infra.BackupRootGetter;
import run.halo.app.migration.Backup;

class BackupUploadOrchestratorTest {

    @TempDir
    Path backupRoot;

    private UploadLogService uploadLogService;
    private BackupRootGetter backupRootGetter;
    private Supplier<Mono<Integer>> maxLogCountSupplier;
    private Map<String, BackupUploadLog> logStore;

    @BeforeEach
    void setUp() {
        logStore = new ConcurrentHashMap<>();
        uploadLogService = mock(UploadLogService.class);
        backupRootGetter = () -> backupRoot;
        maxLogCountSupplier = () -> Mono.just(200);

        when(uploadLogService.trimLogsIfNeeded(anyInt())).thenReturn(Mono.just(0));
        when(uploadLogService.hasActiveUpload(anyString(), any())).thenAnswer(inv -> {
            String backupName = inv.getArgument(0);
            StorageChannelType channel = inv.getArgument(1);
            boolean active = logStore.values().stream()
                .anyMatch(r -> r.getSpec() != null
                    && backupName.equals(r.getSpec().getBackupName())
                    && channel == r.getSpec().getChannel()
                    && (r.getSpec().getStatus() == UploadStatus.PENDING
                        || r.getSpec().getStatus() == UploadStatus.UPLOADING));
            return Mono.just(active);
        });

        when(uploadLogService.createLog(anyString(), anyString(), anyString(), anyLong(), any()))
            .thenAnswer(inv -> {
                BackupUploadLog record = new BackupUploadLog();
                Metadata meta = new Metadata();
                meta.setName("log-" + UUID.randomUUID());
                record.setMetadata(meta);
                record.getSpec().setBatchId(inv.getArgument(0));
                record.getSpec().setBackupName(inv.getArgument(1));
                record.getSpec().setBackupFilename(inv.getArgument(2));
                record.getSpec().setFileSize(inv.getArgument(3));
                record.getSpec().setChannel(inv.getArgument(4));
                record.getSpec().setStatus(UploadStatus.PENDING);
                record.getSpec().setRetryCount(0);
                record.getSpec().setStartedAt(Instant.now());
                logStore.put(meta.getName(), record);
                return Mono.just(record);
            });

        when(uploadLogService.updateLog(anyString(), any())).thenAnswer(inv -> {
            String name = inv.getArgument(0);
            @SuppressWarnings("unchecked")
            Consumer<BackupUploadLog.Spec> mutator = inv.getArgument(1);
            BackupUploadLog record = logStore.get(name);
            mutator.accept(record.getSpec());
            return Mono.just(record);
        });

        when(uploadLogService.findByName(anyString())).thenAnswer(inv -> {
            BackupUploadLog record = logStore.get(inv.getArgument(0));
            return record != null ? Mono.just(record) : Mono.empty();
        });
    }

    @Test
    void transientErrors_retryWithBackoffAndFailCleanlyAfterThreshold() throws Exception {
        Path file = backupRoot.resolve("halo-backup-2026-12-16.zip");
        Files.writeString(file, "backup-data");

        BackupStorageProvider failingProvider = mock(BackupStorageProvider.class);
        when(failingProvider.channelType()).thenReturn(StorageChannelType.BAIDU_NETDISK);
        when(failingProvider.isEnabled()).thenReturn(Mono.just(true));
        when(failingProvider.maxFileSizeBytes()).thenReturn(4L * 1024 * 1024 * 1024);
        when(failingProvider.uploadFile(any(), anyString()))
            .thenReturn(Mono.error(StorageException.retryable(
                "BAIDU_31034", "rate limit hit access_token=secret123", null)));

        BackupUploadOrchestrator orchestrator = new BackupUploadOrchestrator(
            List.of(failingProvider), uploadLogService, backupRootGetter, maxLogCountSupplier,
            3, Duration.ofMillis(5), 1);

        List<BackupUploadLog> results = orchestrator.uploadBackup(
            completedBackup("backup-1", file.getFileName().toString())).block();

        assertThat(results).hasSize(1);
        BackupUploadLog logRecord = results.get(0);
        assertThat(logRecord.getSpec().getStatus()).isEqualTo(UploadStatus.FAILED);
        assertThat(logRecord.getSpec().getRetryCount()).isEqualTo(3);
        assertThat(logRecord.getSpec().getErrorCode()).isEqualTo("BAIDU_31034");
        assertThat(logRecord.getSpec().getErrorMessage()).doesNotContain("secret123");
        // Verify remote cleanup is NEVER invoked on failure
        verify(failingProvider, never()).listBackupFiles();
        verify(failingProvider, never()).deleteRemoteFile(anyString());
    }

    @Test
    void tokenExpired_refreshesCredentialsAndRetriesSuccessfully() throws Exception {
        Path file = backupRoot.resolve("halo-backup-refresh.zip");
        Files.writeString(file, "backup-data");

        AtomicInteger calls = new AtomicInteger(0);
        BackupStorageProvider provider = mock(BackupStorageProvider.class);
        when(provider.channelType()).thenReturn(StorageChannelType.BAIDU_NETDISK);
        when(provider.isEnabled()).thenReturn(Mono.just(true));
        when(provider.maxFileSizeBytes()).thenReturn(4L * 1024 * 1024 * 1024);
        when(provider.getRetentionPolicy()).thenReturn(Mono.just(RetentionPolicy.none()));
        when(provider.refreshCredentials()).thenReturn(Mono.empty());
        when(provider.uploadFile(any(), anyString())).thenAnswer(inv -> {
            if (calls.getAndIncrement() == 0) {
                return Mono.error(StorageException.tokenExpired("BAIDU_111", "token expired"));
            }
            return Mono.just(new StorageUploadResult("/apps/demo/halo-backup-refresh.zip", 11L));
        });

        BackupUploadOrchestrator orchestrator = new BackupUploadOrchestrator(
            List.of(provider), uploadLogService, backupRootGetter, maxLogCountSupplier,
            3, Duration.ofMillis(5), 1);

        List<BackupUploadLog> results = orchestrator.uploadBackup(
            completedBackup("backup-2", file.getFileName().toString())).block();

        assertThat(results).hasSize(1);
        assertThat(results.get(0).getSpec().getStatus()).isEqualTo(UploadStatus.SUCCESS);
        assertThat(results.get(0).getSpec().getRetryCount()).isEqualTo(1);
        verify(provider, times(1)).refreshCredentials();
    }

    @Test
    void safeRemoteCleanup_neverDeletesCurrentFileOrNonMatchingFiles() throws Exception {
        Path file = backupRoot.resolve("halo-backup-newest.zip");
        Files.writeString(file, "backup-data");

        Instant now = Instant.now();
        List<RemoteBackupFile> remoteFiles = List.of(
            new RemoteBackupFile("halo-backup-newest.zip", "/apps/demo/halo-backup-newest.zip",
                11L, now),
            new RemoteBackupFile("halo-backup-old-1.zip", "/apps/demo/halo-backup-old-1.zip",
                11L, now.minusSeconds(3600)),
            new RemoteBackupFile("halo-backup-old-2.zip", "/apps/demo/halo-backup-old-2.zip",
                11L, now.minusSeconds(7200)),
            new RemoteBackupFile("personal-notes.zip", "/apps/demo/personal-notes.zip",
                11L, now.minusSeconds(99999))
        );

        BackupStorageProvider provider = mock(BackupStorageProvider.class);
        when(provider.channelType()).thenReturn(StorageChannelType.BAIDU_NETDISK);
        when(provider.isEnabled()).thenReturn(Mono.just(true));
        when(provider.maxFileSizeBytes()).thenReturn(4L * 1024 * 1024 * 1024);
        when(provider.uploadFile(any(), anyString()))
            .thenReturn(Mono.just(new StorageUploadResult("/apps/demo/halo-backup-newest.zip", 11L)));
        when(provider.getRetentionPolicy()).thenReturn(Mono.just(RetentionPolicy.byCount(1)));
        when(provider.listBackupFiles()).thenReturn(Mono.just(remoteFiles));
        when(provider.deleteRemoteFile(anyString())).thenReturn(Mono.empty());

        BackupUploadOrchestrator orchestrator = new BackupUploadOrchestrator(
            List.of(provider), uploadLogService, backupRootGetter, maxLogCountSupplier,
            3, Duration.ofMillis(5), 1);

        List<BackupUploadLog> results = orchestrator.uploadBackup(
            completedBackup("backup-3", file.getFileName().toString())).block();

        assertThat(results).hasSize(1);
        assertThat(results.get(0).getSpec().getStatus()).isEqualTo(UploadStatus.SUCCESS);
        assertThat(results.get(0).getSpec().getCleanedRemoteCount()).isEqualTo(2);

        verify(provider).deleteRemoteFile("/apps/demo/halo-backup-old-1.zip");
        verify(provider).deleteRemoteFile("/apps/demo/halo-backup-old-2.zip");
        verify(provider, never()).deleteRemoteFile("/apps/demo/halo-backup-newest.zip");
        verify(provider, never()).deleteRemoteFile("/apps/demo/personal-notes.zip");
    }

    @Test
    void multiChannelDispatch_isolatesFailureInOneChannelFromAnother() throws Exception {
        Path file = backupRoot.resolve("halo-backup-multi.zip");
        Files.writeString(file, "backup-data");

        BackupStorageProvider failingProvider = mock(BackupStorageProvider.class);
        when(failingProvider.channelType()).thenReturn(StorageChannelType.BAIDU_NETDISK);
        when(failingProvider.isEnabled()).thenReturn(Mono.just(true));
        when(failingProvider.maxFileSizeBytes()).thenReturn(4L * 1024 * 1024 * 1024);
        when(failingProvider.uploadFile(any(), anyString()))
            .thenReturn(Mono.error(StorageException.nonRetryable("ERR_A", "channel A failed")));

        BackupStorageProvider healthyProvider = mock(BackupStorageProvider.class);
        when(healthyProvider.channelType()).thenReturn(StorageChannelType.BAIDU_NETDISK);
        when(healthyProvider.isEnabled()).thenReturn(Mono.just(true));
        when(healthyProvider.maxFileSizeBytes()).thenReturn(4L * 1024 * 1024 * 1024);
        when(healthyProvider.getRetentionPolicy()).thenReturn(Mono.just(RetentionPolicy.none()));
        when(healthyProvider.uploadFile(any(), anyString()))
            .thenReturn(Mono.just(new StorageUploadResult("/apps/demo/halo-backup-multi.zip", 11L)));

        BackupUploadOrchestrator orchestrator = new BackupUploadOrchestrator(
            List.of(failingProvider, healthyProvider), uploadLogService, backupRootGetter,
            maxLogCountSupplier, 0, Duration.ofMillis(5), 0);

        List<BackupUploadLog> results = orchestrator.uploadBackup(
            completedBackup("backup-4", file.getFileName().toString())).block();

        assertThat(results).hasSize(2);
        assertThat(results.stream().map(r -> r.getSpec().getStatus()))
            .containsExactlyInAnyOrder(UploadStatus.FAILED, UploadStatus.SUCCESS);
    }

    @Test
    void retryUpload_failsWithClearErrorWhenLocalFileWasDeleted() {
        BackupUploadLog failedLog = new BackupUploadLog();
        Metadata meta = new Metadata();
        meta.setName("log-missing-file");
        failedLog.setMetadata(meta);
        failedLog.getSpec().setBackupName("backup-deleted");
        failedLog.getSpec().setBackupFilename("halo-backup-deleted.zip");
        failedLog.getSpec().setChannel(StorageChannelType.BAIDU_NETDISK);
        failedLog.getSpec().setStatus(UploadStatus.FAILED);
        logStore.put(meta.getName(), failedLog);

        BackupUploadOrchestrator orchestrator = new BackupUploadOrchestrator(
            List.of(), uploadLogService, backupRootGetter, maxLogCountSupplier,
            3, Duration.ofMillis(5), 1);

        StepVerifier.create(orchestrator.retryUpload("log-missing-file"))
            .expectErrorSatisfies(err -> {
                assertThat(err).isInstanceOf(StorageException.class);
                assertThat(((StorageException) err).getErrorCode())
                    .isEqualTo("LOCAL_FILE_NOT_FOUND");
            })
            .verify();
    }

    @Test
    void retryUploadAsync_returnsUploadingImmediatelyAndRejectsConcurrentDuplicate() throws Exception {
        Path file = backupRoot.resolve("halo-backup-async.zip");
        Files.writeString(file, "backup-data");

        BackupUploadLog failedLog = new BackupUploadLog();
        Metadata meta = new Metadata();
        meta.setName("log-failed-async");
        failedLog.setMetadata(meta);
        failedLog.getSpec().setBackupName("backup-async");
        failedLog.getSpec().setBackupFilename(file.getFileName().toString());
        failedLog.getSpec().setChannel(StorageChannelType.BAIDU_NETDISK);
        failedLog.getSpec().setStatus(UploadStatus.FAILED);
        logStore.put(meta.getName(), failedLog);

        BackupStorageProvider slowProvider = mock(BackupStorageProvider.class);
        when(slowProvider.channelType()).thenReturn(StorageChannelType.BAIDU_NETDISK);
        when(slowProvider.maxFileSizeBytes()).thenReturn(4L * 1024 * 1024 * 1024);
        when(slowProvider.getRetentionPolicy()).thenReturn(Mono.just(RetentionPolicy.none()));
        when(slowProvider.uploadFile(any(), anyString()))
            .thenReturn(Mono.delay(Duration.ofMillis(200))
                .thenReturn(new StorageUploadResult("/apps/demo/halo-backup-async.zip", 11L)));

        BackupUploadOrchestrator orchestrator = new BackupUploadOrchestrator(
            List.of(slowProvider), uploadLogService, backupRootGetter, maxLogCountSupplier,
            0, Duration.ofMillis(5), 0);

        BackupUploadLog accepted = orchestrator.retryUploadAsync("log-failed-async").block();
        assertThat(accepted).isNotNull();
        assertThat(accepted.getSpec().getStatus()).isEqualTo(UploadStatus.UPLOADING);

        // Second immediate retry on the same backup/channel must be rejected
        StepVerifier.create(orchestrator.retryUploadAsync("log-failed-async"))
            .expectErrorSatisfies(err -> {
                assertThat(err).isInstanceOf(StorageException.class);
                assertThat(((StorageException) err).getErrorCode())
                    .isEqualTo("UPLOAD_ALREADY_IN_PROGRESS");
            })
            .verify();
    }

    private static Backup completedBackup(String name, String filename) {
        Backup backup = new Backup();
        Metadata meta = new Metadata();
        meta.setName(name);
        backup.setMetadata(meta);
        Backup.Status status = new Backup.Status();
        status.setPhase(Backup.Phase.SUCCEEDED);
        status.setFilename(filename);
        backup.setStatus(status);
        return backup;
    }
}

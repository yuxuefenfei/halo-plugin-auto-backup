package cn.wangwenzhu.autobackup.storage;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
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

        when(uploadLogService.createLog(anyString(), anyString(), anyString(), anyLong(), any(),
                any(), any()))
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
                UploadStatus initialStatus = inv.getArgument(5);
                Instant startedAt = inv.getArgument(6);
                record.getSpec().setStatus(initialStatus != null ? initialStatus : UploadStatus.PENDING);
                record.getSpec().setRetryCount(0);
                record.getSpec().setStartedAt(startedAt != null ? startedAt : Instant.now());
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

        when(uploadLogService.findPendingLogsByBackupName(anyString())).thenAnswer(inv -> {
            String backupName = inv.getArgument(0);
            List<BackupUploadLog> pending = logStore.values().stream()
                .filter(r -> r.getSpec() != null
                    && backupName.equals(r.getSpec().getBackupName())
                    && r.getSpec().getStatus() == UploadStatus.PENDING)
                .toList();
            return Mono.just(pending);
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
        when(failingProvider.upload(any(UploadRequest.class)))
            .thenReturn(Mono.error(StorageException.retryable(
                "BAIDU_31034", "rate limit hit access_token=secret123", null)));

        BackupUploadOrchestrator orchestrator = new BackupUploadOrchestrator(
            List.of(failingProvider), uploadLogService, backupRootGetter, maxLogCountSupplier,
            3, Duration.ofMillis(5), 1, new UploadProgressHub(), new RemoteBackupRetentionCleaner());

        List<BackupUploadLog> results = orchestrator.uploadBackup(
            completedBackup("backup-1", file.getFileName().toString())).block();

        assertThat(results).hasSize(1);
        BackupUploadLog logRecord = results.get(0);
        assertThat(logRecord.getSpec().getStatus()).isEqualTo(UploadStatus.FAILED);
        assertThat(logRecord.getSpec().getRetryCount()).isEqualTo(3);
        assertThat(logRecord.getSpec().getErrorCode()).isEqualTo("BAIDU_31034");
        assertThat(logRecord.getSpec().getErrorMessage()).doesNotContain("secret123");
        // Verify remote cleanup is NEVER invoked on failure
        verify(failingProvider, never()).listFiles();
        verify(failingProvider, never()).deleteFile(anyString());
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
        when(provider.upload(any(UploadRequest.class))).thenAnswer(inv -> {
            if (calls.getAndIncrement() == 0) {
                return Mono.error(StorageException.tokenExpired("BAIDU_111", "token expired"));
            }
            return Mono.just(new StorageUploadResult("/apps/demo/halo-backup-refresh.zip", 11L));
        });

        BackupUploadOrchestrator orchestrator = new BackupUploadOrchestrator(
            List.of(provider), uploadLogService, backupRootGetter, maxLogCountSupplier,
            3, Duration.ofMillis(5), 1, new UploadProgressHub(), new RemoteBackupRetentionCleaner());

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
        when(provider.upload(any(UploadRequest.class)))
            .thenReturn(Mono.just(new StorageUploadResult("/apps/demo/halo-backup-newest.zip", 11L)));
        when(provider.getRetentionPolicy()).thenReturn(Mono.just(RetentionPolicy.byCount(1)));
        when(provider.listFiles()).thenReturn(Mono.just(remoteFiles));
        when(provider.deleteFile(anyString())).thenReturn(Mono.empty());

        BackupUploadOrchestrator orchestrator = new BackupUploadOrchestrator(
            List.of(provider), uploadLogService, backupRootGetter, maxLogCountSupplier,
            3, Duration.ofMillis(5), 1, new UploadProgressHub(), new RemoteBackupRetentionCleaner());

        List<BackupUploadLog> results = orchestrator.uploadBackup(
            completedBackup("backup-3", file.getFileName().toString())).block();

        assertThat(results).hasSize(1);
        assertThat(results.get(0).getSpec().getStatus()).isEqualTo(UploadStatus.SUCCESS);
        assertThat(results.get(0).getSpec().getCleanedRemoteCount()).isEqualTo(2);

        verify(provider).deleteFile("/apps/demo/halo-backup-old-1.zip");
        verify(provider).deleteFile("/apps/demo/halo-backup-old-2.zip");
        verify(provider, never()).deleteFile("/apps/demo/halo-backup-newest.zip");
        verify(provider, never()).deleteFile("/apps/demo/personal-notes.zip");
    }

    @Test
    void duplicateChannelRegistration_failsFastInConstructor() {
        BackupStorageProvider first = mock(BackupStorageProvider.class);
        when(first.channelType()).thenReturn(StorageChannelType.BAIDU_NETDISK);

        BackupStorageProvider duplicate = mock(BackupStorageProvider.class);
        when(duplicate.channelType()).thenReturn(StorageChannelType.BAIDU_NETDISK);

        assertThatThrownBy(() -> new BackupUploadOrchestrator(
            List.of(first, duplicate), uploadLogService, backupRootGetter,
            maxLogCountSupplier, 0, Duration.ofMillis(5), 0, new UploadProgressHub(), new RemoteBackupRetentionCleaner()))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("Duplicate BackupStorageProvider");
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
            3, Duration.ofMillis(5), 1, new UploadProgressHub(), new RemoteBackupRetentionCleaner());

        StepVerifier.create(orchestrator.retryUpload("log-missing-file"))
            .expectErrorSatisfies(err -> {
                assertThat(err).isInstanceOf(StorageException.class);
                assertThat(((StorageException) err).getErrorCode())
                    .isEqualTo("LOCAL_FILE_NOT_FOUND");
            })
            .verify();
    }

    @Test
    void retryUpload_returnsUploadingImmediatelyAndRejectsConcurrentDuplicate() throws Exception {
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
        when(slowProvider.upload(any(UploadRequest.class)))
            .thenReturn(Mono.delay(Duration.ofMillis(200))
                .thenReturn(new StorageUploadResult("/apps/demo/halo-backup-async.zip", 11L)));

        BackupUploadOrchestrator orchestrator = new BackupUploadOrchestrator(
            List.of(slowProvider), uploadLogService, backupRootGetter, maxLogCountSupplier,
            0, Duration.ofMillis(5), 0, new UploadProgressHub(), new RemoteBackupRetentionCleaner());

        BackupUploadLog accepted = orchestrator.retryUpload("log-failed-async").block();
        assertThat(accepted).isNotNull();
        assertThat(accepted.getSpec().getStatus()).isEqualTo(UploadStatus.UPLOADING);

        // Second immediate retry on the same backup/channel must be rejected
        StepVerifier.create(orchestrator.retryUpload("log-failed-async"))
            .expectErrorSatisfies(err -> {
                assertThat(err).isInstanceOf(StorageException.class);
                assertThat(((StorageException) err).getErrorCode())
                    .isEqualTo("UPLOAD_ALREADY_IN_PROGRESS");
            })
            .verify();
    }

    @Test
    void preparePendingLogsAndUploadBackup_reusesPendingLogWithoutDuplicate() throws Exception {
        Path file = backupRoot.resolve("20261218160713-backup-pre.zip");
        Files.writeString(file, "zip-content-12345");

        BackupStorageProvider provider = mock(BackupStorageProvider.class);
        when(provider.channelType()).thenReturn(StorageChannelType.BAIDU_NETDISK);
        when(provider.isEnabled()).thenReturn(Mono.just(true));
        when(provider.maxFileSizeBytes()).thenReturn(4L * 1024 * 1024 * 1024);
        when(provider.getRetentionPolicy()).thenReturn(Mono.just(RetentionPolicy.none()));
        when(provider.upload(any(UploadRequest.class)))
            .thenReturn(Mono.just(new StorageUploadResult("/apps/demo/20261218160713-backup-pre.zip", 17L)));

        UploadProgressHub hub = new UploadProgressHub();
        BackupUploadOrchestrator orchestrator = new BackupUploadOrchestrator(
            List.of(provider), uploadLogService, backupRootGetter, maxLogCountSupplier,
            0, Duration.ofMillis(5), 0, hub, new RemoteBackupRetentionCleaner());

        List<BackupUploadLog> prepared = orchestrator.preparePendingLogs("backup-pre").block();
        assertThat(prepared).hasSize(1);
        BackupUploadLog pendingLog = prepared.get(0);
        assertThat(pendingLog.getSpec().getStatus()).isEqualTo(UploadStatus.PENDING);
        assertThat(pendingLog.getSpec().getBackupFilename()).isEmpty();
        assertThat(pendingLog.getSpec().getFileSize()).isZero();
        String originalLogName = pendingLog.getMetadata().getName();
        String originalBatchId = pendingLog.getSpec().getBatchId();

        List<BackupUploadLog> uploaded = orchestrator
            .uploadBackup(completedBackup("backup-pre", file.getFileName().toString()))
            .block();

        assertThat(uploaded).hasSize(1);
        assertThat(logStore).hasSize(1);
        BackupUploadLog finalLog = logStore.get(originalLogName);
        assertThat(finalLog.getSpec().getBatchId()).isEqualTo(originalBatchId);
        assertThat(finalLog.getSpec().getBackupFilename()).isEqualTo(file.getFileName().toString());
        assertThat(finalLog.getSpec().getStatus()).isEqualTo(UploadStatus.SUCCESS);
        assertThat(finalLog.getSpec().getFileSize()).isEqualTo(17L);
    }

    @Test
    void uploadBackup_marksDisabledChannelPendingLogAsFailed() throws Exception {
        Path file = backupRoot.resolve("20261218160713-backup-disabled.zip");
        Files.writeString(file, "zip-content");

        BackupStorageProvider provider = mock(BackupStorageProvider.class);
        when(provider.channelType()).thenReturn(StorageChannelType.BAIDU_NETDISK);
        when(provider.isEnabled()).thenReturn(Mono.just(true));

        BackupUploadOrchestrator orchestrator = new BackupUploadOrchestrator(
            List.of(provider), uploadLogService, backupRootGetter, maxLogCountSupplier,
            0, Duration.ofMillis(5), 0, new UploadProgressHub(), new RemoteBackupRetentionCleaner());

        List<BackupUploadLog> prepared = orchestrator.preparePendingLogs("backup-disabled").block();
        assertThat(prepared).hasSize(1);
        String logName = prepared.get(0).getMetadata().getName();

        // Channel gets disabled while Halo is packing
        when(provider.isEnabled()).thenReturn(Mono.just(false));

        List<BackupUploadLog> result = orchestrator
            .uploadBackup(completedBackup("backup-disabled", file.getFileName().toString()))
            .block();

        assertThat(result).hasSize(1);
        BackupUploadLog updated = logStore.get(logName);
        assertThat(updated.getSpec().getStatus()).isEqualTo(UploadStatus.FAILED);
        assertThat(updated.getSpec().getErrorCode()).isEqualTo("CHANNEL_DISABLED");
        verify(provider, never()).upload(any());
    }

    @Test
    void failPendingLogs_marksAllPendingLogsFailedAndBlocksRetryWithoutFilename() {
        BackupStorageProvider provider = mock(BackupStorageProvider.class);
        when(provider.channelType()).thenReturn(StorageChannelType.BAIDU_NETDISK);
        when(provider.isEnabled()).thenReturn(Mono.just(true));

        BackupUploadOrchestrator orchestrator = new BackupUploadOrchestrator(
            List.of(provider), uploadLogService, backupRootGetter, maxLogCountSupplier,
            0, Duration.ofMillis(5), 0, new UploadProgressHub(), new RemoteBackupRetentionCleaner());

        List<BackupUploadLog> prepared = orchestrator.preparePendingLogs("backup-pack-err").block();
        String logName = prepared.get(0).getMetadata().getName();

        List<BackupUploadLog> failed = orchestrator
            .failPendingLogs("backup-pack-err", "BACKUP_PACK_FAILED", "Halo 备份打包失败")
            .block();

        assertThat(failed).hasSize(1);
        assertThat(logStore.get(logName).getSpec().getStatus()).isEqualTo(UploadStatus.FAILED);
        assertThat(logStore.get(logName).getSpec().getErrorCode()).isEqualTo("BACKUP_PACK_FAILED");

        StepVerifier.create(orchestrator.retryUpload(logName))
            .expectErrorSatisfies(err -> {
                assertThat(err).isInstanceOf(StorageException.class);
                assertThat(((StorageException) err).getErrorCode())
                    .isEqualTo("LOCAL_FILE_NOT_FOUND");
            })
            .verify();
    }

    @Test
    void uploadBackup_createsLogWhenChannelEnabledDuringPacking() throws Exception {
        Path file = backupRoot.resolve("20261218160713-backup-newly-enabled.zip");
        Files.writeString(file, "zip-content-new");

        BackupStorageProvider provider = mock(BackupStorageProvider.class);
        when(provider.channelType()).thenReturn(StorageChannelType.BAIDU_NETDISK);
        when(provider.isEnabled()).thenReturn(Mono.just(false));
        when(provider.maxFileSizeBytes()).thenReturn(4L * 1024 * 1024 * 1024);
        when(provider.getRetentionPolicy()).thenReturn(Mono.just(RetentionPolicy.none()));
        when(provider.upload(any(UploadRequest.class)))
            .thenReturn(Mono.just(new StorageUploadResult(
                "/apps/demo/20261218160713-backup-newly-enabled.zip", 15L)));

        BackupUploadOrchestrator orchestrator = new BackupUploadOrchestrator(
            List.of(provider), uploadLogService, backupRootGetter, maxLogCountSupplier,
            0, Duration.ofMillis(5), 0, new UploadProgressHub(), new RemoteBackupRetentionCleaner());

        // Initially disabled while backup starts -> no PENDING log created
        assertThat(orchestrator.preparePendingLogs("backup-newly-enabled").block()).isEmpty();
        assertThat(logStore).isEmpty();

        // Channel gets enabled before packing finishes
        when(provider.isEnabled()).thenReturn(Mono.just(true));

        List<BackupUploadLog> uploaded = orchestrator
            .uploadBackup(completedBackup("backup-newly-enabled", file.getFileName().toString()))
            .block();

        assertThat(uploaded).hasSize(1);
        assertThat(logStore).hasSize(1);
        BackupUploadLog created = uploaded.get(0);
        assertThat(created.getSpec().getStatus()).isEqualTo(UploadStatus.SUCCESS);
        assertThat(created.getSpec().getBackupFilename()).isEqualTo(file.getFileName().toString());
    }

    @Test
    void tryResolveSafeLocalPath_rejectsPathTraversal() {
        assertThat(BackupUploadOrchestrator.tryResolveSafeLocalPath(backupRoot, "halo-backup-1.zip"))
            .isNotNull();
        assertThat(BackupUploadOrchestrator.tryResolveSafeLocalPath(backupRoot, "../secret.zip"))
            .isNull();
        assertThat(BackupUploadOrchestrator.tryResolveSafeLocalPath(backupRoot, "..\\secret.zip"))
            .isNull();
        assertThat(BackupUploadOrchestrator.tryResolveSafeLocalPath(backupRoot, "."))
            .isNull();
    }

    @Test
    void shutdown_cancelsInFlightAsyncUpload() throws Exception {
        Path file = backupRoot.resolve("20261223-backup-shutdown.zip");
        Files.writeString(file, "zip-bytes");

        java.util.concurrent.CountDownLatch uploadStarted = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch uploadCancelled = new java.util.concurrent.CountDownLatch(1);

        BackupStorageProvider provider = mock(BackupStorageProvider.class);
        when(provider.channelType()).thenReturn(StorageChannelType.BAIDU_NETDISK);
        when(provider.isEnabled()).thenReturn(Mono.just(true));
        when(provider.maxFileSizeBytes()).thenReturn(1024L * 1024L);
        when(provider.getRetentionPolicy()).thenReturn(Mono.just(RetentionPolicy.none()));
        when(provider.upload(any(UploadRequest.class))).thenReturn(
            Mono.<StorageUploadResult>never()
                .doOnSubscribe(sub -> uploadStarted.countDown())
                .doOnCancel(uploadCancelled::countDown));

        BackupUploadOrchestrator orchestrator = new BackupUploadOrchestrator(
            List.of(provider), uploadLogService, backupRootGetter, maxLogCountSupplier,
            0, Duration.ofMillis(5), 0, new UploadProgressHub(), new RemoteBackupRetentionCleaner());

        orchestrator.dispatchBackupUploadAsync(
            completedBackup("backup-shutdown", file.getFileName().toString()));

        assertThat(uploadStarted.await(3, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
        orchestrator.shutdown();
        assertThat(uploadCancelled.await(3, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
    }

    @Test
    void retryUpload_createsUploadingLogDirectlyWithoutExtraUpdate() throws Exception {
        Path file = backupRoot.resolve("halo-backup-direct-uploading.zip");
        Files.writeString(file, "backup-data");

        BackupUploadLog failedLog = new BackupUploadLog();
        Metadata meta = new Metadata();
        meta.setName("log-failed-direct");
        failedLog.setMetadata(meta);
        failedLog.getSpec().setBackupName("backup-direct");
        failedLog.getSpec().setBackupFilename(file.getFileName().toString());
        failedLog.getSpec().setChannel(StorageChannelType.BAIDU_NETDISK);
        failedLog.getSpec().setStatus(UploadStatus.FAILED);
        logStore.put(meta.getName(), failedLog);

        BackupStorageProvider slowProvider = mock(BackupStorageProvider.class);
        when(slowProvider.channelType()).thenReturn(StorageChannelType.BAIDU_NETDISK);
        when(slowProvider.maxFileSizeBytes()).thenReturn(4L * 1024 * 1024 * 1024);
        when(slowProvider.getRetentionPolicy()).thenReturn(Mono.just(RetentionPolicy.none()));
        when(slowProvider.upload(any(UploadRequest.class)))
            .thenReturn(Mono.never());

        BackupUploadOrchestrator orchestrator = new BackupUploadOrchestrator(
            List.of(slowProvider), uploadLogService, backupRootGetter, maxLogCountSupplier,
            0, Duration.ofMillis(5), 0, new UploadProgressHub(), new RemoteBackupRetentionCleaner());

        BackupUploadLog accepted = orchestrator.retryUpload("log-failed-direct").block();
        assertThat(accepted).isNotNull();
        assertThat(accepted.getSpec().getStatus()).isEqualTo(UploadStatus.UPLOADING);

        verify(uploadLogService).createLog(anyString(), anyString(), anyString(), anyLong(),
            any(), org.mockito.ArgumentMatchers.eq(UploadStatus.UPLOADING), any());
        verify(uploadLogService, never()).updateLog(anyString(), any());
        orchestrator.shutdown();
    }

    @Test
    void retryUpload_rejectsWhenShuttingDown() throws Exception {
        Path file = backupRoot.resolve("halo-backup-shutdown-retry.zip");
        Files.writeString(file, "backup-data");

        BackupUploadLog failedLog = new BackupUploadLog();
        Metadata meta = new Metadata();
        meta.setName("log-failed-shutdown");
        failedLog.setMetadata(meta);
        failedLog.getSpec().setBackupName("backup-shutdown-retry");
        failedLog.getSpec().setBackupFilename(file.getFileName().toString());
        failedLog.getSpec().setChannel(StorageChannelType.BAIDU_NETDISK);
        failedLog.getSpec().setStatus(UploadStatus.FAILED);
        logStore.put(meta.getName(), failedLog);

        BackupStorageProvider provider = mock(BackupStorageProvider.class);
        when(provider.channelType()).thenReturn(StorageChannelType.BAIDU_NETDISK);
        when(provider.maxFileSizeBytes()).thenReturn(4L * 1024 * 1024 * 1024);

        BackupUploadOrchestrator orchestrator = new BackupUploadOrchestrator(
            List.of(provider), uploadLogService, backupRootGetter, maxLogCountSupplier,
            0, Duration.ofMillis(5), 0, new UploadProgressHub(), new RemoteBackupRetentionCleaner());
        orchestrator.shutdown();

        StepVerifier.create(orchestrator.retryUpload("log-failed-shutdown"))
            .expectErrorSatisfies(err -> {
                assertThat(err).isInstanceOf(StorageException.class);
                assertThat(((StorageException) err).getErrorCode())
                    .isEqualTo("PLUGIN_SHUTTING_DOWN");
            })
            .verify();

        verify(uploadLogService, never()).createLog(
            anyString(), anyString(), anyString(), anyLong(), any(), any(), any());
    }

    @Test
    void executeWithRetry_doesNotEagerlyRefreshOrRetryWhenRetryLogUpdateFails() throws Exception {
        Path file = backupRoot.resolve("halo-backup-lazy-retry.zip");
        Files.writeString(file, "backup-data");

        AtomicInteger updateCalls = new AtomicInteger(0);
        org.mockito.Mockito.doAnswer(inv -> {
            int call = updateCalls.incrementAndGet();
            String name = inv.getArgument(0);
            @SuppressWarnings("unchecked")
            Consumer<BackupUploadLog.Spec> mutator = inv.getArgument(1);
            BackupUploadLog record = logStore.get(name);
            if (call == 2) {
                return Mono.error(new IllegalStateException("db write failed"));
            }
            mutator.accept(record.getSpec());
            return Mono.just(record);
        }).when(uploadLogService).updateLog(anyString(), any());

        BackupStorageProvider provider = mock(BackupStorageProvider.class);
        when(provider.channelType()).thenReturn(StorageChannelType.BAIDU_NETDISK);
        when(provider.isEnabled()).thenReturn(Mono.just(true));
        when(provider.maxFileSizeBytes()).thenReturn(4L * 1024 * 1024 * 1024);
        when(provider.upload(any(UploadRequest.class)))
            .thenReturn(Mono.error(StorageException.tokenExpired("BAIDU_111", "expired")));
        when(provider.refreshCredentials()).thenReturn(Mono.empty());

        BackupUploadOrchestrator orchestrator = new BackupUploadOrchestrator(
            List.of(provider), uploadLogService, backupRootGetter, maxLogCountSupplier,
            1, Duration.ofMillis(5), 1, new UploadProgressHub(), new RemoteBackupRetentionCleaner());

        List<BackupUploadLog> results = orchestrator.uploadBackup(
            completedBackup("backup-lazy-retry", file.getFileName().toString())).block();

        assertThat(results).hasSize(1);
        assertThat(results.get(0).getSpec().getStatus()).isEqualTo(UploadStatus.FAILED);
        verify(provider, never()).refreshCredentials();
        verify(provider, times(1)).upload(any(UploadRequest.class));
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

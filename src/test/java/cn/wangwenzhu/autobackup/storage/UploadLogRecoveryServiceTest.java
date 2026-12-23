package cn.wangwenzhu.autobackup.storage;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import cn.wangwenzhu.autobackup.log.BackupUploadLog;
import cn.wangwenzhu.autobackup.log.UploadLogService;
import cn.wangwenzhu.autobackup.log.UploadStatus;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import reactor.core.publisher.Mono;
import run.halo.app.extension.Metadata;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.migration.Backup;

class UploadLogRecoveryServiceTest {

    private static final Instant FIXED_NOW = Instant.parse("2026-12-21T08:00:00Z");

    @TempDir
    Path backupRoot;

    private UploadLogService uploadLogService;
    private ReactiveExtensionClient reactiveClient;
    private Map<String, BackupUploadLog> logStore;
    private UploadLogRecoveryService recoveryService;

    @BeforeEach
    void setUp() {
        logStore = new ConcurrentHashMap<>();
        uploadLogService = mock(UploadLogService.class);
        reactiveClient = mock(ReactiveExtensionClient.class);

        when(uploadLogService.updateLog(anyString(), any())).thenAnswer(inv -> {
            String name = inv.getArgument(0);
            @SuppressWarnings("unchecked")
            Consumer<BackupUploadLog.Spec> mutator = inv.getArgument(1);
            BackupUploadLog record = logStore.get(name);
            mutator.accept(record.getSpec());
            return Mono.just(record);
        });
        when(reactiveClient.delete(any(Backup.class))).thenAnswer(inv -> Mono.just(inv.getArgument(0)));
        when(reactiveClient.update(any(Backup.class))).thenAnswer(inv -> Mono.just(inv.getArgument(0)));

        recoveryService = new UploadLogRecoveryService(
            uploadLogService, reactiveClient, () -> backupRoot,
            Clock.fixed(FIXED_NOW, ZoneOffset.UTC));
    }

    @Test
    void uploadingLogWithIntactLocalBackup_marksFailedAndPreservesBackup() throws Exception {
        Path zip = backupRoot.resolve("halo-backup-ok.zip");
        Files.writeString(zip, "valid-zip-content");

        BackupUploadLog logRecord = activeLog("log-uploading", "backup-ok",
            "halo-backup-ok.zip", 17L, UploadStatus.UPLOADING);
        Backup backup = backup("backup-ok", Backup.Phase.SUCCEEDED, "halo-backup-ok.zip", true);

        when(uploadLogService.findActiveLogs()).thenReturn(Mono.just(List.of(logRecord)));
        when(reactiveClient.fetch(eq(Backup.class), eq("backup-ok"))).thenReturn(Mono.just(backup));

        Integer count = recoveryService.recoverInterruptedLogs().block();

        assertThat(count).isEqualTo(1);
        assertThat(logRecord.getSpec().getStatus()).isEqualTo(UploadStatus.FAILED);
        assertThat(logRecord.getSpec().getErrorCode())
            .isEqualTo(UploadLogRecoveryService.INTERRUPTED_ERROR_CODE);
        assertThat(logRecord.getSpec().getErrorMessage()).contains("重新上传");
        verify(reactiveClient, never()).delete(any(Backup.class));
    }

    @Test
    void pendingLogWithIncompleteBackup_marksFailedAndDeletesIncompleteBackup() {
        BackupUploadLog logRecord = activeLog("log-pending-running", "backup-running",
            "", 0L, UploadStatus.PENDING);
        Backup backup = backup("backup-running", Backup.Phase.RUNNING, null, false);

        when(uploadLogService.findActiveLogs()).thenReturn(Mono.just(List.of(logRecord)));
        when(reactiveClient.fetch(eq(Backup.class), eq("backup-running")))
            .thenReturn(Mono.just(backup));

        Integer count = recoveryService.recoverInterruptedLogs().block();

        assertThat(count).isEqualTo(1);
        assertThat(logRecord.getSpec().getStatus()).isEqualTo(UploadStatus.FAILED);
        assertThat(logRecord.getSpec().getErrorCode())
            .isEqualTo(UploadLogRecoveryService.INTERRUPTED_ERROR_CODE);
        verify(reactiveClient).delete(backup);
    }

    @Test
    void orphanPendingLog_marksFailedWithoutDeleting() {
        BackupUploadLog logRecord = activeLog("log-orphan", "backup-missing",
            "", 0L, UploadStatus.PENDING);

        when(uploadLogService.findActiveLogs()).thenReturn(Mono.just(List.of(logRecord)));
        when(reactiveClient.fetch(eq(Backup.class), eq("backup-missing")))
            .thenReturn(Mono.empty());

        Integer count = recoveryService.recoverInterruptedLogs().block();

        assertThat(count).isEqualTo(1);
        assertThat(logRecord.getSpec().getStatus()).isEqualTo(UploadStatus.FAILED);
        assertThat(logRecord.getSpec().getErrorCode())
            .isEqualTo(UploadLogRecoveryService.INTERRUPTED_ERROR_CODE);
        verify(reactiveClient, never()).delete(any(Backup.class));
    }

    @Test
    void pendingLogWithCompletedBackup_backfillsFileMarksDispatchedAndFailsLog() throws Exception {
        Path zip = backupRoot.resolve("halo-backup-done.zip");
        Files.writeString(zip, "completed-zip-bytes");

        BackupUploadLog logRecord = activeLog("log-pending-done", "backup-done",
            "", 0L, UploadStatus.PENDING);
        Backup backup = backup("backup-done", Backup.Phase.SUCCEEDED, "halo-backup-done.zip", false);

        when(uploadLogService.findActiveLogs()).thenReturn(Mono.just(List.of(logRecord)));
        when(reactiveClient.fetch(eq(Backup.class), eq("backup-done"))).thenReturn(Mono.just(backup));

        Integer count = recoveryService.recoverInterruptedLogs().block();

        assertThat(count).isEqualTo(1);
        assertThat(logRecord.getSpec().getStatus()).isEqualTo(UploadStatus.FAILED);
        assertThat(logRecord.getSpec().getBackupFilename()).isEqualTo("halo-backup-done.zip");
        assertThat(logRecord.getSpec().getFileSize()).isEqualTo(19L);
        assertThat(backup.getMetadata().getAnnotations())
            .containsEntry(BackupUploadReconciler.UPLOAD_DISPATCHED_ANNOTATION, "true");
        verify(reactiveClient).update(backup);
        verify(reactiveClient, never()).delete(any(Backup.class));
    }

    @Test
    void logsCreatedAtOrAfterStartupCutoff_areSkipped() {
        BackupUploadLog preStartup = activeLog("log-before", "backup-before",
            "", 0L, UploadStatus.PENDING);
        preStartup.getSpec().setStartedAt(FIXED_NOW.minusSeconds(1));

        BackupUploadLog atStartup = activeLog("log-at-startup", "backup-at",
            "", 0L, UploadStatus.PENDING);
        atStartup.getSpec().setStartedAt(FIXED_NOW);

        BackupUploadLog postStartup = activeLog("log-after", "backup-after",
            "", 0L, UploadStatus.UPLOADING);
        postStartup.getSpec().setStartedAt(FIXED_NOW.plusSeconds(1));

        Backup oldBackup = backup("backup-before", Backup.Phase.RUNNING, null, false);

        when(uploadLogService.findActiveLogs())
            .thenReturn(Mono.just(List.of(preStartup, atStartup, postStartup)));
        when(reactiveClient.fetch(eq(Backup.class), eq("backup-before")))
            .thenReturn(Mono.just(oldBackup));

        Integer count = recoveryService.recoverInterruptedLogs(FIXED_NOW).block();

        assertThat(count).isEqualTo(1);
        assertThat(preStartup.getSpec().getStatus()).isEqualTo(UploadStatus.FAILED);
        assertThat(atStartup.getSpec().getStatus()).isEqualTo(UploadStatus.PENDING);
        assertThat(postStartup.getSpec().getStatus()).isEqualTo(UploadStatus.UPLOADING);
        verify(reactiveClient).delete(oldBackup);
        verify(reactiveClient, never()).fetch(eq(Backup.class), eq("backup-at"));
        verify(reactiveClient, never()).fetch(eq(Backup.class), eq("backup-after"));
    }

    private BackupUploadLog activeLog(String name, String backupName, String filename,
        long size, UploadStatus status) {
        BackupUploadLog record = new BackupUploadLog();
        Metadata meta = new Metadata();
        meta.setName(name);
        record.setMetadata(meta);
        record.getSpec().setBackupName(backupName);
        record.getSpec().setBackupFilename(filename);
        record.getSpec().setFileSize(size);
        record.getSpec().setChannel(StorageChannelType.BAIDU_NETDISK);
        record.getSpec().setStatus(status);
        record.getSpec().setStartedAt(FIXED_NOW.minusSeconds(120));
        logStore.put(name, record);
        return record;
    }

    private static Backup backup(String name, Backup.Phase phase, String filename, boolean dispatched) {
        Backup backup = new Backup();
        Metadata meta = new Metadata();
        meta.setName(name);
        Map<String, String> annotations = new HashMap<>();
        annotations.put(BackupUploadReconciler.MANAGED_ANNOTATION, "true");
        if (dispatched) {
            annotations.put(BackupUploadReconciler.UPLOAD_DISPATCHED_ANNOTATION, "true");
        }
        meta.setAnnotations(annotations);
        backup.setMetadata(meta);
        backup.getStatus().setPhase(phase);
        backup.getStatus().setFilename(filename);
        return backup;
    }
}

package cn.wangwenzhu.autobackup.storage;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ExtensionClient;
import run.halo.app.extension.Metadata;
import run.halo.app.extension.controller.Reconciler;
import run.halo.app.migration.Backup;

class BackupUploadReconcilerTest {

    private static final Instant FIXED_NOW = Instant.parse("2026-12-17T12:00:00Z");

    private ExtensionClient client;
    private BackupUploadOrchestrator orchestrator;
    private java.util.List<String> cleanedBackups;
    private BackupUploadReconciler reconciler;

    @BeforeEach
    void setUp() {
        client = mock(ExtensionClient.class);
        orchestrator = mock(BackupUploadOrchestrator.class);
        cleanedBackups = new java.util.ArrayList<>();
        when(orchestrator.failPendingLogs(any(), any(), any())).thenReturn(Mono.just(List.of()));
        reconciler = new BackupUploadReconciler(
            client, orchestrator, Clock.fixed(FIXED_NOW, ZoneOffset.UTC), cleanedBackups::add);
    }

    @Test
    void shouldRequeueWithFixedShortIntervalWhilePendingOrRunning() {
        Backup backup = managedBackup("backup-1", Backup.Phase.RUNNING, null,
            FIXED_NOW.minus(Duration.ofSeconds(10)));
        when(client.fetch(Backup.class, "backup-1")).thenReturn(Optional.of(backup));

        Reconciler.Result result = reconciler.reconcile(new Reconciler.Request("backup-1"));

        assertThat(result.reEnqueue()).isTrue();
        assertThat(result.retryAfter()).isEqualTo(BackupUploadReconciler.POLL_INTERVAL);
        verify(client, never()).update(any());
        verify(orchestrator, never()).dispatchBackupUploadAsync(any());
        verify(orchestrator, never()).failPendingLogs(any(), any(), any());
        assertThat(cleanedBackups).isEmpty();
    }

    @Test
    void shouldStopWaitingAndFailPendingLogsAfterMaxWaitDuration() {
        Backup backup = managedBackup("backup-stuck", Backup.Phase.RUNNING, null,
            FIXED_NOW.minus(Duration.ofMinutes(36)));
        when(client.fetch(Backup.class, "backup-stuck")).thenReturn(Optional.of(backup));

        Reconciler.Result result = reconciler.reconcile(new Reconciler.Request("backup-stuck"));

        assertThat(result.reEnqueue()).isFalse();
        assertThat(backup.getMetadata().getAnnotations())
            .containsEntry(BackupUploadReconciler.UPLOAD_DISPATCHED_ANNOTATION, "true");
        verify(client).update(backup);
        verify(orchestrator, never()).dispatchBackupUploadAsync(any());
        verify(orchestrator).failPendingLogs(
            eq("backup-stuck"), eq("BACKUP_PACK_TIMEOUT"), contains("35"));
        assertThat(cleanedBackups).isEmpty();
    }

    @Test
    void shouldStopPollingAndFailPendingLogsWhenBackupFailed() {
        Backup backup = managedBackup("backup-failed", Backup.Phase.FAILED, null,
            FIXED_NOW.minus(Duration.ofSeconds(5)));
        backup.getStatus().setFailureMessage("disk full");
        when(client.fetch(Backup.class, "backup-failed")).thenReturn(Optional.of(backup));

        Reconciler.Result result = reconciler.reconcile(new Reconciler.Request("backup-failed"));

        assertThat(result.reEnqueue()).isFalse();
        assertThat(backup.getMetadata().getAnnotations())
            .containsEntry(BackupUploadReconciler.UPLOAD_DISPATCHED_ANNOTATION, "true");
        verify(client).update(backup);
        verify(orchestrator, never()).dispatchBackupUploadAsync(any());
        verify(orchestrator).failPendingLogs(
            eq("backup-failed"), eq("BACKUP_PACK_FAILED"), contains("disk full"));
        assertThat(cleanedBackups).isEmpty();
    }

    @Test
    void shouldDispatchOnceWhenBackupSucceeded() {
        Backup backup = managedBackup("backup-ok", Backup.Phase.SUCCEEDED,
            "20261217120000-backup-ok.zip", FIXED_NOW.minus(Duration.ofSeconds(5)));
        when(client.fetch(Backup.class, "backup-ok")).thenReturn(Optional.of(backup));

        Reconciler.Result result = reconciler.reconcile(new Reconciler.Request("backup-ok"));

        assertThat(result.reEnqueue()).isFalse();
        assertThat(backup.getMetadata().getAnnotations())
            .containsEntry(BackupUploadReconciler.UPLOAD_DISPATCHED_ANNOTATION, "true");
        verify(client).update(backup);
        verify(orchestrator).dispatchBackupUploadAsync(backup);
        assertThat(cleanedBackups).containsExactly("backup-ok");
    }

    @Test
    void shouldIgnoreUnmanagedOrAlreadyDispatchedBackup() {
        Backup unmanaged = new Backup();
        Metadata meta = new Metadata();
        meta.setName("backup-manual");
        unmanaged.setMetadata(meta);
        unmanaged.getStatus().setPhase(Backup.Phase.SUCCEEDED);
        unmanaged.getStatus().setFilename("manual.zip");
        when(client.fetch(Backup.class, "backup-manual")).thenReturn(Optional.of(unmanaged));

        Backup dispatched = managedBackup("backup-done", Backup.Phase.SUCCEEDED, "done.zip",
            FIXED_NOW.minus(Duration.ofSeconds(5)));
        dispatched.getMetadata().getAnnotations()
            .put(BackupUploadReconciler.UPLOAD_DISPATCHED_ANNOTATION, "true");
        when(client.fetch(Backup.class, "backup-done")).thenReturn(Optional.of(dispatched));

        assertThat(reconciler.reconcile(new Reconciler.Request("backup-manual")).reEnqueue())
            .isFalse();
        assertThat(reconciler.reconcile(new Reconciler.Request("backup-done")).reEnqueue())
            .isFalse();
        verify(orchestrator, never()).dispatchBackupUploadAsync(any());
        verify(orchestrator, never()).failPendingLogs(any(), any(), any());
        assertThat(cleanedBackups).isEmpty();
    }

    private static Backup managedBackup(String name, Backup.Phase phase, String filename,
        Instant createdAt) {
        Metadata metadata = new Metadata();
        metadata.setName(name);
        metadata.setCreationTimestamp(createdAt);
        metadata.setAnnotations(new HashMap<>(Map.of(
            BackupUploadReconciler.MANAGED_ANNOTATION, "true"
        )));
        Backup backup = new Backup();
        backup.setMetadata(metadata);
        backup.getStatus().setPhase(phase);
        backup.getStatus().setFilename(filename);
        return backup;
    }
}

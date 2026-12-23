package cn.wangwenzhu.autobackup;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import cn.wangwenzhu.autobackup.log.UploadLogService;
import cn.wangwenzhu.autobackup.storage.BackupUploadOrchestrator;
import cn.wangwenzhu.autobackup.storage.BackupUploadReconciler;
import cn.wangwenzhu.autobackup.storage.StorageException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.springframework.data.domain.Sort;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ExtensionClient;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.Metadata;
import run.halo.app.migration.Backup;

class AutoBackupTaskTest {

    private static final Instant FIXED_NOW = Instant.parse("2026-12-18T08:00:00Z");

    private ExtensionClient client;
    private BaseConfigService baseConfigService;
    private UploadLogService uploadLogService;
    private BackupUploadOrchestrator orchestrator;
    private AutoBackupTask task;

    @BeforeEach
    void setUp() {
        client = mock(ExtensionClient.class);
        baseConfigService = mock(BaseConfigService.class);
        uploadLogService = mock(UploadLogService.class);
        orchestrator = mock(BackupUploadOrchestrator.class);

        when(baseConfigService.getConfig()).thenReturn(Mono.just(BaseConfigService.defaultConfig()));
        when(uploadLogService.findActiveBackupNames()).thenReturn(Mono.just(Set.of()));
        when(orchestrator.preparePendingLogs(any())).thenReturn(Mono.just(List.of()));
        when(orchestrator.failPendingLogs(any(), any(), any())).thenReturn(Mono.just(List.of()));

        task = new AutoBackupTask(
            client, baseConfigService, uploadLogService, orchestrator,
            Clock.fixed(FIXED_NOW, ZoneOffset.UTC));
    }

    @Test
    void triggerBackupNow_preparesPendingLogsBeforeCreatingBackup() {
        when(client.listAll(eq(Backup.class), any(ListOptions.class), any(Sort.class)))
            .thenReturn(List.of());

        Backup created = task.triggerBackupNow();

        assertThat(created.getMetadata().getName()).startsWith("backup-");
        assertThat(created.getMetadata().getAnnotations())
            .containsEntry(BackupUploadReconciler.MANAGED_ANNOTATION, "true");

        InOrder order = inOrder(orchestrator, client);
        order.verify(orchestrator).preparePendingLogs(created.getMetadata().getName());
        order.verify(client).create(created);
    }

    @Test
    void triggerBackupNow_rejectsWhenManagedBackupIsAlreadyPacking() {
        Backup running = managedBackup("backup-active", Backup.Phase.RUNNING,
            FIXED_NOW.minus(Duration.ofSeconds(15)));
        when(client.listAll(eq(Backup.class), any(ListOptions.class), any(Sort.class)))
            .thenReturn(List.of(running));

        assertThatThrownBy(task::triggerBackupNow)
            .isInstanceOf(StorageException.class)
            .satisfies(err -> {
                StorageException se = (StorageException) err;
                assertThat(se.getErrorCode()).isEqualTo("BACKUP_ALREADY_IN_PROGRESS");
                assertThat(se.getMessage()).contains("backup-active");
            });

        verify(orchestrator, never()).preparePendingLogs(any());
        verify(client, never()).create(any());
    }

    @Test
    void triggerBackupNow_ignoresTimedOutOrUnmanagedRunningBackups() {
        Backup timedOut = managedBackup("backup-stale", Backup.Phase.RUNNING,
            FIXED_NOW.minus(Duration.ofMinutes(40)));
        Backup unmanaged = new Backup();
        Metadata meta = new Metadata();
        meta.setName("backup-manual");
        meta.setCreationTimestamp(FIXED_NOW.minus(Duration.ofSeconds(5)));
        unmanaged.setMetadata(meta);
        unmanaged.getStatus().setPhase(Backup.Phase.RUNNING);

        when(client.listAll(eq(Backup.class), any(ListOptions.class), any(Sort.class)))
            .thenReturn(List.of(timedOut, unmanaged));

        Backup created = task.triggerBackupNow();

        assertThat(created).isNotNull();
        verify(orchestrator).preparePendingLogs(created.getMetadata().getName());
        verify(client).create(created);
    }

    @Test
    void triggerBackupNow_marksPendingLogsFailedWhenBackupCreateThrows() {
        when(client.listAll(eq(Backup.class), any(ListOptions.class), any(Sort.class)))
            .thenReturn(List.of());
        doThrow(new IllegalStateException("db down")).when(client).create(any(Backup.class));

        assertThatThrownBy(task::triggerBackupNow)
            .isInstanceOf(IllegalStateException.class);

        verify(orchestrator).failPendingLogs(any(), eq("BACKUP_CREATE_FAILED"), any());
    }

    @Test
    void calculateBackupExpiration_clampsBetween7And30Days() {
        assertThat(AutoBackupTask.calculateBackupExpiration(new AutoBackupConfig("HOUR", 1, 2)))
            .isEqualTo(Duration.ofDays(7));
        assertThat(AutoBackupTask.calculateBackupExpiration(new AutoBackupConfig("DAY", 3, 5)))
            .isEqualTo(Duration.ofDays(18));
        assertThat(AutoBackupTask.calculateBackupExpiration(new AutoBackupConfig("DAY", 7, 10)))
            .isEqualTo(Duration.ofDays(30));
    }

    @Test
    void triggerBackupNow_setsDynamicExpiresAtFromBaseConfig() {
        when(baseConfigService.getConfig())
            .thenReturn(Mono.just(new AutoBackupConfig("DAY", 3, 5)));
        when(client.listAll(eq(Backup.class), any(ListOptions.class), any(Sort.class)))
            .thenReturn(List.of());

        Backup created = task.triggerBackupNow();

        assertThat(created.getSpec().getExpiresAt())
            .isEqualTo(FIXED_NOW.plus(Duration.ofDays(18)));
        verify(client, never()).delete(any());
    }

    @Test
    void cleanupOldLocalBackupsSafely_swallowsDeleteErrors() {
        Backup newer = managedBackup("backup-newer", Backup.Phase.SUCCEEDED,
            FIXED_NOW.minus(Duration.ofHours(2)));
        Backup older = managedBackup("backup-older", Backup.Phase.SUCCEEDED,
            FIXED_NOW.minus(Duration.ofDays(2)));
        when(client.listAll(eq(Backup.class), any(ListOptions.class), any(Sort.class)))
            .thenReturn(List.of(newer, older));
        doThrow(new IllegalStateException("already deleted")).when(client).delete(older);

        task.cleanupOldLocalBackupsSafely("backup-newer", new AutoBackupConfig("DAY", 3, 1));

        verify(client).delete(older);
    }

    @Test
    void cleanupOldLocalBackupsSafely_countsOnlySucceededNonDeletingBackups() {
        Backup pending = managedBackup("backup-pending", Backup.Phase.PENDING,
            FIXED_NOW.minus(Duration.ofSeconds(10)));
        Backup failed = managedBackup("backup-failed", Backup.Phase.FAILED,
            FIXED_NOW.minus(Duration.ofMinutes(5)));
        Backup deleting = managedBackup("backup-deleting", Backup.Phase.SUCCEEDED,
            FIXED_NOW.minus(Duration.ofHours(1)));
        deleting.getMetadata().setDeletionTimestamp(FIXED_NOW);
        Backup okNewest = managedBackup("backup-ok-2", Backup.Phase.SUCCEEDED,
            FIXED_NOW.minus(Duration.ofHours(2)));
        Backup okSecond = managedBackup("backup-ok-1", Backup.Phase.SUCCEEDED,
            FIXED_NOW.minus(Duration.ofDays(1)));
        Backup okOldest = managedBackup("backup-ok-0", Backup.Phase.SUCCEEDED,
            FIXED_NOW.minus(Duration.ofDays(3)));

        when(client.listAll(eq(Backup.class), any(ListOptions.class), any(Sort.class)))
            .thenReturn(List.of(pending, failed, deleting, okNewest, okSecond, okOldest));

        task.cleanupOldLocalBackupsSafely("backup-ok-2", new AutoBackupConfig("DAY", 3, 2));

        verify(client, never()).delete(pending);
        verify(client, never()).delete(failed);
        verify(client, never()).delete(deleting);
        verify(client, never()).delete(okNewest);
        verify(client, never()).delete(okSecond);
        verify(client).delete(okOldest);
    }

    @Test
    void cleanupOldLocalBackupsSafely_skipsCleanupWhenActiveUploadQueryFails() {
        Backup newer = managedBackup("backup-newer", Backup.Phase.SUCCEEDED,
            FIXED_NOW.minus(Duration.ofHours(2)));
        Backup older = managedBackup("backup-older", Backup.Phase.SUCCEEDED,
            FIXED_NOW.minus(Duration.ofDays(2)));
        when(client.listAll(eq(Backup.class), any(ListOptions.class), any(Sort.class)))
            .thenReturn(List.of(newer, older));
        when(uploadLogService.findActiveBackupNames())
            .thenReturn(Mono.error(new IllegalStateException("db timeout")));

        task.cleanupOldLocalBackupsSafely("backup-newer", new AutoBackupConfig("DAY", 3, 1));

        verify(client, never()).delete(any());
    }

    private static Backup managedBackup(String name, Backup.Phase phase, Instant createdAt) {
        Metadata metadata = new Metadata();
        metadata.setName(name);
        metadata.setCreationTimestamp(createdAt);
        metadata.setAnnotations(new HashMap<>(Map.of(
            BackupUploadReconciler.MANAGED_ANNOTATION, "true"
        )));
        Backup backup = new Backup();
        backup.setMetadata(metadata);
        backup.getStatus().setPhase(phase);
        return backup;
    }
}

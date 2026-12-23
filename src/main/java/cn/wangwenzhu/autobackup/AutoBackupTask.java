package cn.wangwenzhu.autobackup;

import cn.wangwenzhu.autobackup.log.UploadLogService;
import cn.wangwenzhu.autobackup.scheduled.AbstractReschedulingConfigurer;
import cn.wangwenzhu.autobackup.storage.BackupUploadOrchestrator;
import cn.wangwenzhu.autobackup.storage.BackupUploadReconciler;
import cn.wangwenzhu.autobackup.storage.SecretMasker;
import cn.wangwenzhu.autobackup.storage.StorageException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.Sort;
import org.springframework.scheduling.config.Task;
import org.springframework.scheduling.config.TriggerTask;
import org.springframework.scheduling.support.PeriodicTrigger;
import org.springframework.stereotype.Component;
import run.halo.app.extension.ExtensionClient;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.Metadata;
import run.halo.app.extension.index.query.Queries;
import run.halo.app.migration.Backup;

@Slf4j
@Component
public class AutoBackupTask extends AbstractReschedulingConfigurer {

    public static final Duration MIN_BACKUP_EXPIRATION = Duration.ofDays(7);
    public static final Duration MAX_BACKUP_EXPIRATION = Duration.ofDays(30);

    private static final Map<String, ChronoUnit> TIME_UNIT_MAPPING = Map.of(
        "HOUR", ChronoUnit.HOURS,
        "DAY", ChronoUnit.DAYS
    );

    private final ExtensionClient client;
    private final BaseConfigService baseConfigService;
    private final UploadLogService uploadLogService;
    private final BackupUploadOrchestrator orchestrator;
    private final Clock clock;
    private final Object triggerLock = new Object();

    @Autowired
    public AutoBackupTask(ExtensionClient client, BaseConfigService baseConfigService,
        UploadLogService uploadLogService, BackupUploadOrchestrator orchestrator) {
        this(client, baseConfigService, uploadLogService, orchestrator, Clock.systemUTC());
    }

    AutoBackupTask(ExtensionClient client, BaseConfigService baseConfigService,
        UploadLogService uploadLogService, BackupUploadOrchestrator orchestrator, Clock clock) {
        // 启动/重启插件时不立即抢跑执行备份，避免在 Scheme 与 Reconciler 就绪前触发，也避免升级插件时产生冗余备份
        super(false);
        this.client = client;
        this.baseConfigService = baseConfigService;
        this.uploadLogService = uploadLogService;
        this.orchestrator = orchestrator;
        this.clock = clock;
    }

    /**
     * 立即创建一个带插件托管标记的 Halo 备份任务。
     * 创建前先拦截并发打包中的托管备份；随后为已启用存储渠道预创建 PENDING 日志，
     * 再提交 Halo Backup，确保前端立即可见“等待打包”状态且与 Reconciler 零竞态。
     * 本地旧备份清理延后到 BackupUploadReconciler 确认新备份打包成功（SUCCEEDED）后再执行。
     */
    public Backup triggerBackupNow() {
        synchronized (triggerLock) {
            Optional<String> packingBackupName = findInProgressManagedBackupName();
            if (packingBackupName.isPresent()) {
                throw StorageException.nonRetryable(
                    "BACKUP_ALREADY_IN_PROGRESS",
                    "当前已有备份正在打包中（" + packingBackupName.get() + "），请稍候");
            }

            log.info("Auto backup task started");

            String seq = Long.toHexString(clock.millis());
            String backupName = "backup-" + seq;

            preparePendingLogsSafely(backupName);

            var metadata = new Metadata();
            metadata.setName(backupName);
            Map<String, String> annotations = new HashMap<>();
            annotations.put(BackupUploadReconciler.MANAGED_ANNOTATION, "true");
            metadata.setAnnotations(annotations);

            var backup = new Backup();
            backup.setMetadata(metadata);
            backup.getSpec().setFormat("zip");

            AutoBackupConfig config = loadBaseConfigBlocking();
            Instant expiresAt = clock.instant().plus(calculateBackupExpiration(config));
            backup.getSpec().setExpiresAt(expiresAt);

            try {
                client.create(backup);
            } catch (RuntimeException err) {
                failPendingLogsSafely(backupName, "BACKUP_CREATE_FAILED",
                    "创建 Halo 备份任务失败: " + SecretMasker.sanitize(err.getMessage()));
                throw err;
            }
            log.info("Auto backup task finished creating backup {}", backupName);
            return backup;
        }
    }

    private void autoBackup() {
        try {
            triggerBackupNow();
        } catch (StorageException err) {
            if ("BACKUP_ALREADY_IN_PROGRESS".equals(err.getErrorCode())) {
                log.info("Skipping scheduled backup: {}", err.getMessage());
                return;
            }
            throw err;
        }
    }

    private Optional<String> findInProgressManagedBackupName() {
        List<Backup> backups = client.listAll(
            Backup.class,
            ListOptions.builder().fieldQuery(Queries.empty()).build(),
            Sort.by(Sort.Order.desc("metadata.creationTimestamp"))
        );
        Instant now = Instant.now(clock);
        return backups.stream()
            .filter(this::isManagedActivePackingBackup)
            .filter(b -> !isPackingTimedOut(b, now))
            .map(b -> b.getMetadata().getName())
            .findFirst();
    }

    private boolean isManagedActivePackingBackup(Backup backup) {
        if (backup == null || backup.getMetadata() == null
            || backup.getMetadata().getName() == null
            || backup.getMetadata().getDeletionTimestamp() != null) {
            return false;
        }
        Map<String, String> annotations = backup.getMetadata().getAnnotations();
        if (annotations == null
            || !"true".equals(annotations.get(BackupUploadReconciler.MANAGED_ANNOTATION))
            || "true".equals(annotations.get(BackupUploadReconciler.UPLOAD_DISPATCHED_ANNOTATION))) {
            return false;
        }
        return isBackupInProgress(backup);
    }

    private boolean isPackingTimedOut(Backup backup, Instant now) {
        Instant createdAt = backup.getMetadata() != null
            ? backup.getMetadata().getCreationTimestamp() : null;
        return createdAt != null
            && Duration.between(createdAt, now).compareTo(BackupUploadReconciler.MAX_WAIT_DURATION) > 0;
    }

    private void preparePendingLogsSafely(String backupName) {
        try {
            orchestrator.preparePendingLogs(backupName).block(Duration.ofSeconds(5));
        } catch (Exception e) {
            log.warn("Failed to pre-create PENDING upload logs for backup {}: {}",
                backupName, SecretMasker.sanitize(e.getMessage()));
        }
    }

    private void failPendingLogsSafely(String backupName, String errorCode, String errorMessage) {
        try {
            orchestrator.failPendingLogs(backupName, errorCode, errorMessage)
                .block(Duration.ofSeconds(5));
        } catch (Exception e) {
            log.warn("Failed to mark PENDING upload logs as FAILED for backup {}: {}",
                backupName, SecretMasker.sanitize(e.getMessage()));
        }
    }

    /**
     * 仅统计已打包成功（SUCCEEDED）且未标记删除的本地备份，清理超出 maxBackupCount 的旧备份，
     * 同时跳过刚完成的备份以及云端仍处于 PENDING/UPLOADING 状态的记录，防止删光可用备份或误删上传中文件。
     */
    public void cleanupOldLocalBackupsSafely(String newlyCompletedBackupName) {
        cleanupOldLocalBackupsSafely(newlyCompletedBackupName, null);
    }

    void cleanupOldLocalBackupsSafely(String newlyCompletedBackupName, AutoBackupConfig config) {
        try {
            AutoBackupConfig effective = config != null ? config : loadBaseConfigBlocking();
            int maxBackupCount = Math.max(1, effective.getMaxBackupCount());
            Set<String> activeUploadBackupNames = fetchActiveUploadBackupNames();

            List<Backup> backups = client.listAll(
                Backup.class,
                ListOptions.builder().fieldQuery(Queries.empty()).build(),
                Sort.by(Sort.Order.desc("metadata.creationTimestamp"))
            );

            backups.stream()
                .filter(b -> b.getMetadata() != null && b.getMetadata().getName() != null)
                .filter(b -> b.getMetadata().getDeletionTimestamp() == null)
                .filter(AutoBackupTask::isBackupSucceeded)
                .skip(maxBackupCount)
                .filter(b -> !b.getMetadata().getName().equals(newlyCompletedBackupName))
                .filter(b -> {
                    boolean uploading = activeUploadBackupNames.contains(b.getMetadata().getName());
                    if (uploading) {
                        log.info("Skipping local cleanup for backup {} because cloud upload is in progress",
                            b.getMetadata().getName());
                    }
                    return !uploading;
                })
                .forEach(oldBackup -> {
                    try {
                        client.delete(oldBackup);
                    } catch (Exception e) {
                        log.warn("Failed to delete old local backup {}: {}",
                            oldBackup.getMetadata().getName(), SecretMasker.sanitize(e.getMessage()));
                    }
                });
        } catch (Exception e) {
            log.warn("Failed to clean up old local backups: {}", SecretMasker.sanitize(e.getMessage()));
        }
    }

    private static boolean isBackupSucceeded(Backup backup) {
        Backup.Status status = backup.getStatus();
        return status != null && status.getPhase() == Backup.Phase.SUCCEEDED;
    }

    static Duration calculateBackupExpiration(AutoBackupConfig config) {
        AutoBackupConfig effective = config != null ? config : BaseConfigService.defaultConfig();
        ChronoUnit unit = TIME_UNIT_MAPPING.getOrDefault(effective.getTimeUnit(), ChronoUnit.DAYS);
        int interval = Math.max(1, effective.getInterval());
        int maxBackupCount = Math.max(1, effective.getMaxBackupCount());
        Duration retentionWindow = Duration.of(interval, unit).multipliedBy(maxBackupCount + 1L);
        if (retentionWindow.compareTo(MIN_BACKUP_EXPIRATION) < 0) {
            return MIN_BACKUP_EXPIRATION;
        }
        if (retentionWindow.compareTo(MAX_BACKUP_EXPIRATION) > 0) {
            return MAX_BACKUP_EXPIRATION;
        }
        return retentionWindow;
    }

    private static boolean isBackupInProgress(Backup backup) {
        Backup.Status status = backup.getStatus();
        Backup.Phase phase = status != null ? status.getPhase() : null;
        return phase == null || phase == Backup.Phase.PENDING || phase == Backup.Phase.RUNNING;
    }

    private AutoBackupConfig loadBaseConfigBlocking() {
        try {
            AutoBackupConfig cfg = baseConfigService.getConfig().block(Duration.ofSeconds(5));
            return cfg != null ? cfg : BaseConfigService.defaultConfig();
        } catch (Exception e) {
            log.warn("Failed to load base config, using defaults: {}", e.getMessage());
            return BaseConfigService.defaultConfig();
        }
    }

    private Set<String> fetchActiveUploadBackupNames() {
        try {
            Set<String> names = uploadLogService.findActiveBackupNames()
                .block(Duration.ofSeconds(5));
            return names != null ? names : Set.of();
        } catch (Exception e) {
            log.warn("Failed to query active upload logs before local cleanup: {}",
                e.getMessage());
            return Set.of();
        }
    }

    @Override
    public Task configureTask() {
        return new TriggerTask(this::autoBackup, triggerContext -> {
            AutoBackupConfig config = loadBaseConfigBlocking();
            ChronoUnit unit = TIME_UNIT_MAPPING.get(config.getTimeUnit());
            if (unit != null && config.getInterval() > 0) {
                PeriodicTrigger trigger = new PeriodicTrigger(
                    Duration.of(config.getInterval(), unit));
                return trigger.nextExecution(triggerContext);
            }
            return null;
        });
    }
}

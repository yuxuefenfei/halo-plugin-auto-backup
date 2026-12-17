package cn.wangwenzhu.autobackup;

import cn.wangwenzhu.autobackup.log.UploadLogService;
import cn.wangwenzhu.autobackup.scheduled.AbstractReschedulingConfigurer;
import cn.wangwenzhu.autobackup.storage.BackupUploadReconciler;
import java.time.Duration;
import java.time.temporal.ChronoUnit;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.time.DateUtils;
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

    private static final Map<String, ChronoUnit> TIME_UNIT_MAPPING = Map.of(
        "HOUR", ChronoUnit.HOURS,
        "DAY", ChronoUnit.DAYS
    );

    private final ExtensionClient client;
    private final BaseConfigService baseConfigService;
    private final UploadLogService uploadLogService;

    public AutoBackupTask(ExtensionClient client, BaseConfigService baseConfigService,
        UploadLogService uploadLogService) {
        // 启动/重启插件时不立即抢跑执行备份，避免在 Scheme 与 Reconciler 就绪前触发，也避免升级插件时产生冗余备份
        super(false);
        this.client = client;
        this.baseConfigService = baseConfigService;
        this.uploadLogService = uploadLogService;
    }

    /**
     * 立即创建一个带插件托管标记的 Halo 备份任务，并顺带执行安全的本地旧备份清理。
     * 这里只负责触发 Halo 打包；云端上传交由 BackupUploadReconciler 在 phase=SUCCEEDED 后异步分发，
     * 避免定时任务线程被大文件上传阻塞。
     */
    public Backup triggerBackupNow() {
        log.info("Auto backup task started");

        String seq = Long.toHexString(System.currentTimeMillis());

        var metadata = new Metadata();
        metadata.setName("backup-" + seq);
        Map<String, String> annotations = new HashMap<>();
        annotations.put(BackupUploadReconciler.MANAGED_ANNOTATION, "true");
        metadata.setAnnotations(annotations);

        var backup = new Backup();
        backup.setMetadata(metadata);
        backup.getSpec().setFormat("zip");

        Date expiresAt = DateUtils.addDays(new Date(), 7);
        backup.getSpec().setExpiresAt(expiresAt.toInstant());

        client.create(backup);
        cleanupOldLocalBackupsSafely(metadata.getName());

        log.info("Auto backup task finished creating backup {}", metadata.getName());
        return backup;
    }

    private void autoBackup() {
        triggerBackupNow();
    }

    /**
     * 清理超出 maxBackupCount 的本地旧备份，但跳过刚创建的备份、仍在打包中的备份（PENDING/RUNNING）
     * 以及云端处于 PENDING/UPLOADING 状态的记录，防止打包或分片上传途中文件被提前删除。
     */
    void cleanupOldLocalBackupsSafely(String newlyCreatedBackupName) {
        AutoBackupConfig config = loadBaseConfigBlocking();
        int maxBackupCount = Math.max(1, config.getMaxBackupCount());
        Set<String> activeUploadBackupNames = fetchActiveUploadBackupNames();

        List<Backup> backups = client.listAll(
            Backup.class,
            ListOptions.builder().fieldQuery(Queries.empty()).build(),
            Sort.by(Sort.Order.desc("metadata.creationTimestamp"))
        );

        backups.stream()
            .skip(maxBackupCount)
            .filter(b -> b.getMetadata() != null && b.getMetadata().getName() != null)
            .filter(b -> !b.getMetadata().getName().equals(newlyCreatedBackupName))
            .filter(b -> !isBackupInProgress(b))
            .filter(b -> {
                boolean uploading = activeUploadBackupNames.contains(b.getMetadata().getName());
                if (uploading) {
                    log.info("Skipping local cleanup for backup {} because cloud upload is in progress",
                        b.getMetadata().getName());
                }
                return !uploading;
            })
            .forEach(client::delete);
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

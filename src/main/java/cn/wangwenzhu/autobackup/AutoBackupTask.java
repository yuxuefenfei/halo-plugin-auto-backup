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
import java.util.Optional;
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
import run.halo.app.plugin.SettingFetcher;

@Slf4j
@Component
public class AutoBackupTask extends AbstractReschedulingConfigurer {

    private static final Map<String, ChronoUnit> TIME_UNIT_MAPPING = Map.of(
        "HOUR", ChronoUnit.HOURS,
        "DAY", ChronoUnit.DAYS
    );

    private final ExtensionClient client;
    private final SettingFetcher settingFetcher;
    private final UploadLogService uploadLogService;

    public AutoBackupTask(ExtensionClient client, SettingFetcher settingFetcher,
        UploadLogService uploadLogService) {
        super(true);
        this.client = client;
        this.settingFetcher = settingFetcher;
        this.uploadLogService = uploadLogService;
    }

    /**
     * Triggers a plugin-managed Halo Backup immediately and performs safe local cleanup.
     * Cloud upload is automatically dispatched by BackupUploadReconciler once Halo completes packaging.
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
     * Cleans up old local backups beyond maxBackupCount while protecting any backup
     * currently in PENDING/UPLOADING cloud upload state (and never deleting the newly created one).
     */
    void cleanupOldLocalBackupsSafely(String newlyCreatedBackupName) {
        Optional<AutoBackupConfig> config = settingFetcher.fetch("base", AutoBackupConfig.class);
        if (config.isEmpty()) {
            return;
        }
        int maxBackupCount = Math.max(1, config.get().getMaxBackupCount());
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
            Optional<AutoBackupConfig> config =
                settingFetcher.fetch("base", AutoBackupConfig.class);

            if (config.isPresent()) {
                String timeUnit = config.get().getTimeUnit();
                int interval = config.get().getInterval();
                ChronoUnit unit = TIME_UNIT_MAPPING.get(timeUnit);
                if (unit != null && interval > 0) {
                    PeriodicTrigger trigger = new PeriodicTrigger(Duration.of(interval, unit));
                    return trigger.nextExecution(triggerContext);
                }
            }
            return null;
        });
    }
}

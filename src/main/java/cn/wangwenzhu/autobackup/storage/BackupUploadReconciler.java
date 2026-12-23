package cn.wangwenzhu.autobackup.storage;

import cn.wangwenzhu.autobackup.AutoBackupTask;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.function.Consumer;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import reactor.core.scheduler.Schedulers;
import run.halo.app.extension.ExtensionClient;
import run.halo.app.extension.controller.Controller;
import run.halo.app.extension.controller.ControllerBuilder;
import run.halo.app.extension.controller.Reconciler;
import run.halo.app.migration.Backup;

/**
 * 监听 Halo Backup 资源变更，在插件生成的备份打包完成后触发云端上传。
 * 仅处理携带 MANAGED_ANNOTATION 的备份，避免误传用户手动创建的临时备份；
 * 由于 Halo 核心在“仅更新 status 字段”时不会推送 Watcher.onUpdate 事件，
 * 因此在备份仍处于 PENDING/RUNNING 阶段时按固定 3 秒间隔轮询至打包完成，并设置 35 分钟超时熔断防空转；
 * 若打包失败或超时，则同步将预创建的 PENDING 上传日志收口为 FAILED。
 */
@Slf4j
@Component
public class BackupUploadReconciler implements Reconciler<Reconciler.Request> {

    public static final String MANAGED_ANNOTATION = "autobackup.wangwenzhu.cn/managed";
    public static final String UPLOAD_DISPATCHED_ANNOTATION =
        "autobackup.wangwenzhu.cn/upload-dispatched";

    public static final Duration POLL_INTERVAL = Duration.ofSeconds(3);
    public static final Duration MAX_WAIT_DURATION = Duration.ofMinutes(35);

    private final ExtensionClient client;
    private final BackupUploadOrchestrator orchestrator;
    private final Clock clock;
    private final Consumer<String> localBackupCleaner;

    @Autowired
    public BackupUploadReconciler(ExtensionClient client, BackupUploadOrchestrator orchestrator,
        AutoBackupTask autoBackupTask) {
        this(client, orchestrator, Clock.systemUTC(),
            autoBackupTask::cleanupOldLocalBackupsSafely);
    }

    BackupUploadReconciler(ExtensionClient client, BackupUploadOrchestrator orchestrator,
        Clock clock) {
        this(client, orchestrator, clock, ignored -> { });
    }

    BackupUploadReconciler(ExtensionClient client, BackupUploadOrchestrator orchestrator,
        Clock clock, Consumer<String> localBackupCleaner) {
        this.client = client;
        this.orchestrator = orchestrator;
        this.clock = clock;
        this.localBackupCleaner = localBackupCleaner != null ? localBackupCleaner : ignored -> { };
    }

    @Override
    public Result reconcile(Request request) {
        return client.fetch(Backup.class, request.name())
            .map(this::reconcileBackup)
            .orElseGet(Result::doNotRetry);
    }

    private Result reconcileBackup(Backup backup) {
        if (backup.getMetadata() == null
            || backup.getMetadata().getDeletionTimestamp() != null) {
            return Result.doNotRetry();
        }
        Map<String, String> annotations = backup.getMetadata().getAnnotations();
        if (annotations == null || !"true".equals(annotations.get(MANAGED_ANNOTATION))) {
            return Result.doNotRetry();
        }
        if ("true".equals(annotations.get(UPLOAD_DISPATCHED_ANNOTATION))) {
            return Result.doNotRetry();
        }

        String backupName = backup.getMetadata().getName();
        Backup.Status status = backup.getStatus();
        Backup.Phase phase = status != null ? status.getPhase() : null;
        if (phase == Backup.Phase.FAILED) {
            markDispatched(backup, annotations);
            String reason = buildPackFailureMessage(status);
            log.warn("Plugin-managed backup {} failed during packing: {}", backupName, reason);
            failPendingLogsAsync(backupName, "BACKUP_PACK_FAILED", reason);
            return Result.doNotRetry();
        }

        String filename = status != null ? status.getFilename() : null;
        if (phase != Backup.Phase.SUCCEEDED || filename == null || filename.isBlank()) {
            Instant createdAt = backup.getMetadata().getCreationTimestamp();
            if (createdAt != null
                && Duration.between(createdAt, Instant.now(clock)).compareTo(MAX_WAIT_DURATION) > 0) {
                markDispatched(backup, annotations);
                String timeoutMsg = "等待 Halo 备份打包超时（超过 "
                    + MAX_WAIT_DURATION.toMinutes() + " 分钟）";
                log.warn("Stop waiting for plugin-managed backup {} after {} minutes (phase={})",
                    backupName, MAX_WAIT_DURATION.toMinutes(), phase);
                failPendingLogsAsync(backupName, "BACKUP_PACK_TIMEOUT", timeoutMsg);
                return Result.doNotRetry();
            }
            return Result.requeue(POLL_INTERVAL);
        }

        markDispatched(backup, annotations);

        log.info("Detected completed plugin-managed backup {} (file={}), dispatching cloud upload",
            backupName, filename);

        orchestrator.dispatchBackupUploadAsync(backup);
        localBackupCleaner.accept(backupName);
        return Result.doNotRetry();
    }

    private void markDispatched(Backup backup, Map<String, String> annotations) {
        Map<String, String> updatedAnnotations = new HashMap<>(annotations);
        updatedAnnotations.put(UPLOAD_DISPATCHED_ANNOTATION, "true");
        backup.getMetadata().setAnnotations(updatedAnnotations);
        client.update(backup);
    }

    private void failPendingLogsAsync(String backupName, String errorCode, String errorMessage) {
        orchestrator.failPendingLogs(backupName, errorCode, errorMessage)
            .subscribeOn(Schedulers.boundedElastic())
            .subscribe(
                failed -> log.info("Marked {} pending upload log(s) as FAILED for backup {} ({})",
                    failed.size(), backupName, errorCode),
                err -> log.error("Failed to close pending upload logs for backup {}: {}",
                    backupName, SecretMasker.sanitize(err.getMessage()))
            );
    }

    private static String buildPackFailureMessage(Backup.Status status) {
        if (status != null && status.getFailureMessage() != null
            && !status.getFailureMessage().isBlank()) {
            return "Halo 备份打包失败: " + SecretMasker.sanitize(status.getFailureMessage());
        }
        if (status != null && status.getFailureReason() != null
            && !status.getFailureReason().isBlank()) {
            return "Halo 备份打包失败: " + SecretMasker.sanitize(status.getFailureReason());
        }
        return "Halo 备份打包失败";
    }

    @Override
    public Controller setupWith(ControllerBuilder builder) {
        return builder
            .extension(new Backup())
            .minDelay(POLL_INTERVAL)
            .maxDelay(POLL_INTERVAL)
            .syncAllOnStart(false)
            .build();
    }
}

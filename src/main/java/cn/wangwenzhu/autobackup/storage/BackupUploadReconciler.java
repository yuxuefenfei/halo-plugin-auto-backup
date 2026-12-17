package cn.wangwenzhu.autobackup.storage;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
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
 * 因此在备份仍处于 PENDING/RUNNING 阶段时返回 new Result(true, null)，
 * 借助 Halo Controller 原生指数退避（2s -> 30s）轮询至打包完成，并设置 35 分钟超时熔断防空转。
 */
@Slf4j
@Component
public class BackupUploadReconciler implements Reconciler<Reconciler.Request> {

    public static final String MANAGED_ANNOTATION = "autobackup.wangwenzhu.cn/managed";
    public static final String UPLOAD_DISPATCHED_ANNOTATION =
        "autobackup.wangwenzhu.cn/upload-dispatched";

    static final Duration MIN_POLL_DELAY = Duration.ofSeconds(2);
    static final Duration MAX_POLL_DELAY = Duration.ofSeconds(30);
    static final Duration MAX_WAIT_DURATION = Duration.ofMinutes(35);

    private final ExtensionClient client;
    private final BackupUploadOrchestrator orchestrator;
    private final Clock clock;

    @Autowired
    public BackupUploadReconciler(ExtensionClient client, BackupUploadOrchestrator orchestrator) {
        this(client, orchestrator, Clock.systemUTC());
    }

    BackupUploadReconciler(ExtensionClient client, BackupUploadOrchestrator orchestrator,
        Clock clock) {
        this.client = client;
        this.orchestrator = orchestrator;
        this.clock = clock;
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

        Backup.Status status = backup.getStatus();
        Backup.Phase phase = status != null ? status.getPhase() : null;
        if (phase == Backup.Phase.FAILED) {
            return Result.doNotRetry();
        }

        String filename = status != null ? status.getFilename() : null;
        if (phase != Backup.Phase.SUCCEEDED || filename == null || filename.isBlank()) {
            Instant createdAt = backup.getMetadata().getCreationTimestamp();
            if (createdAt != null
                && Duration.between(createdAt, Instant.now(clock)).compareTo(MAX_WAIT_DURATION) > 0) {
                log.warn("Stop waiting for plugin-managed backup {} after {} minutes (phase={})",
                    backup.getMetadata().getName(), MAX_WAIT_DURATION.toMinutes(), phase);
                return Result.doNotRetry();
            }
            // retryAfter 传 null，交由 Halo DefaultController 按 minDelay(2s) -> maxDelay(30s) 做指数退避
            return new Result(true, null);
        }

        Map<String, String> updatedAnnotations = new HashMap<>(annotations);
        updatedAnnotations.put(UPLOAD_DISPATCHED_ANNOTATION, "true");
        backup.getMetadata().setAnnotations(updatedAnnotations);
        client.update(backup);

        log.info("Detected completed plugin-managed backup {} (file={}), dispatching cloud upload",
            backup.getMetadata().getName(), filename);

        orchestrator.uploadBackup(backup)
            .subscribeOn(Schedulers.boundedElastic())
            .subscribe(
                results -> log.info("Finished cloud upload dispatch for backup {}: {} channel(s)",
                    backup.getMetadata().getName(), results.size()),
                err -> log.error("Cloud upload dispatch error for backup {}: {}",
                    backup.getMetadata().getName(), SecretMasker.sanitize(err.getMessage()))
            );
        return Result.doNotRetry();
    }

    @Override
    public Controller setupWith(ControllerBuilder builder) {
        return builder
            .extension(new Backup())
            .minDelay(MIN_POLL_DELAY)
            .maxDelay(MAX_POLL_DELAY)
            .syncAllOnStart(false)
            .build();
    }
}

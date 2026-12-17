package cn.wangwenzhu.autobackup.storage;

import java.util.HashMap;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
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
 * 派发前先写入 UPLOAD_DISPATCHED_ANNOTATION 做幂等防重，防止 Reconciler 重复触发同一份归档。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class BackupUploadReconciler implements Reconciler<Reconciler.Request> {

    public static final String MANAGED_ANNOTATION = "autobackup.wangwenzhu.cn/managed";
    public static final String UPLOAD_DISPATCHED_ANNOTATION =
        "autobackup.wangwenzhu.cn/upload-dispatched";

    private final ExtensionClient client;
    private final BackupUploadOrchestrator orchestrator;


    @Override
    public Result reconcile(Request request) {
        client.fetch(Backup.class, request.name()).ifPresent(backup -> {
            if (backup.getMetadata() == null
                || backup.getMetadata().getDeletionTimestamp() != null) {
                return;
            }
            Map<String, String> annotations = backup.getMetadata().getAnnotations();
            if (annotations == null || !"true".equals(annotations.get(MANAGED_ANNOTATION))) {
                return;
            }
            if ("true".equals(annotations.get(UPLOAD_DISPATCHED_ANNOTATION))) {
                return;
            }
            Backup.Status status = backup.getStatus();
            if (status == null || status.getPhase() != Backup.Phase.SUCCEEDED
                || status.getFilename() == null || status.getFilename().isBlank()) {
                return;
            }

            Map<String, String> updatedAnnotations = new HashMap<>(annotations);
            updatedAnnotations.put(UPLOAD_DISPATCHED_ANNOTATION, "true");
            backup.getMetadata().setAnnotations(updatedAnnotations);
            client.update(backup);

            log.info("Detected completed plugin-managed backup {} (file={}), dispatching cloud upload",
                backup.getMetadata().getName(), status.getFilename());

            orchestrator.uploadBackup(backup)
                .subscribeOn(Schedulers.boundedElastic())
                .subscribe(
                    results -> log.info("Finished cloud upload dispatch for backup {}: {} channel(s)",
                        backup.getMetadata().getName(), results.size()),
                    err -> log.error("Cloud upload dispatch error for backup {}: {}",
                        backup.getMetadata().getName(), SecretMasker.sanitize(err.getMessage()))
                );
        });
        return Result.doNotRetry();
    }

    @Override
    public Controller setupWith(ControllerBuilder builder) {
        return builder
            .extension(new Backup())
            .syncAllOnStart(false)
            .build();
    }
}

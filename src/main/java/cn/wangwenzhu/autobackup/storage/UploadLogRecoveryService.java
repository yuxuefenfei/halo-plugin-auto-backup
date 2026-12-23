package cn.wangwenzhu.autobackup.storage;

import cn.wangwenzhu.autobackup.log.BackupUploadLog;
import cn.wangwenzhu.autobackup.log.UploadLogService;
import cn.wangwenzhu.autobackup.log.UploadStatus;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.infra.BackupRootGetter;
import run.halo.app.migration.Backup;

/**
 * 插件启动时的中断任务自愈服务。
 * 将重启前遗留的 PENDING / UPLOADING 日志统一收口为 FAILED，不做自动续传：
 * - 若关联 Backup 已打包完成且本地归档完整，则保留本地文件并回填文件名/大小供用户手动重传，同时标记 upload-dispatched；
 * - 若关联 Backup 尚未打包完成或处于异常状态，则删除该不完整的 Backup 资源以清理半成品；
 * - 若找不到关联 Backup（孤儿日志），直接将日志收口为 FAILED。
 */
@Slf4j
@Service
public class UploadLogRecoveryService {

    public static final String INTERRUPTED_ERROR_CODE = "PLUGIN_RESTART_INTERRUPTED";
    private static final String MSG_INTACT_LOCAL_FILE =
        "插件重启导致上传中断，本地备份文件完整，可点击重新上传";
    private static final String MSG_INCOMPLETE_OR_MISSING_BACKUP =
        "插件重启导致上传中断，关联的本地备份未完成或已不存在";

    private final UploadLogService uploadLogService;
    private final ReactiveExtensionClient reactiveClient;
    private final BackupRootGetter backupRootGetter;
    private final Clock clock;

    @Autowired
    public UploadLogRecoveryService(
        UploadLogService uploadLogService,
        ReactiveExtensionClient reactiveClient,
        BackupRootGetter backupRootGetter) {
        this(uploadLogService, reactiveClient, backupRootGetter, Clock.systemUTC());
    }

    UploadLogRecoveryService(
        UploadLogService uploadLogService,
        ReactiveExtensionClient reactiveClient,
        BackupRootGetter backupRootGetter,
        Clock clock) {
        this.uploadLogService = uploadLogService;
        this.reactiveClient = reactiveClient;
        this.backupRootGetter = backupRootGetter;
        this.clock = clock;
    }

    public void recoverInterruptedLogsAsync() {
        Instant startupCutoff = clock.instant();
        recoverInterruptedLogs(startupCutoff)
            .subscribeOn(Schedulers.boundedElastic())
            .subscribe(
                count -> {
                    if (count > 0) {
                        log.info("Recovered {} interrupted upload log(s) from previous run", count);
                    }
                },
                err -> log.warn("Failed to recover interrupted upload logs on startup: {}",
                    SecretMasker.sanitize(err.getMessage()))
            );
    }

    public Mono<Integer> recoverInterruptedLogs() {
        return recoverInterruptedLogs(clock.instant());
    }

    public Mono<Integer> recoverInterruptedLogs(Instant startupCutoff) {
        return uploadLogService.findActiveLogs()
            .defaultIfEmpty(List.of())
            .flatMap(activeLogs -> {
                if (activeLogs.isEmpty()) {
                    return Mono.just(0);
                }
                List<BackupUploadLog> preStartupLogs = activeLogs.stream()
                    .filter(record -> isBeforeStartupCutoff(record, startupCutoff))
                    .toList();
                if (preStartupLogs.isEmpty()) {
                    return Mono.just(0);
                }
                Set<String> handledBackups = ConcurrentHashMap.newKeySet();
                return Flux.fromIterable(preStartupLogs)
                    .concatMap(record -> recoverSingleLog(record, handledBackups)
                        .thenReturn(1)
                        .onErrorResume(err -> {
                            String name = record.getMetadata() != null
                                ? record.getMetadata().getName() : "unknown";
                            log.warn("Failed to recover interrupted upload log {}: {}",
                                name, SecretMasker.sanitize(err.getMessage()));
                            return Mono.just(0);
                        }))
                    .reduce(0, Integer::sum);
            });
    }

    private static boolean isBeforeStartupCutoff(BackupUploadLog record, Instant startupCutoff) {
        if (startupCutoff == null || record == null || record.getSpec() == null) {
            return true;
        }
        Instant startedAt = record.getSpec().getStartedAt();
        return startedAt == null || startedAt.isBefore(startupCutoff);
    }

    private Mono<Void> recoverSingleLog(BackupUploadLog record, Set<String> handledBackups) {
        if (record == null || record.getMetadata() == null
            || record.getMetadata().getName() == null) {
            return Mono.empty();
        }
        String logName = record.getMetadata().getName();
        BackupUploadLog.Spec spec = record.getSpec();
        String backupName = spec != null ? spec.getBackupName() : null;
        Instant startedAt = spec != null && spec.getStartedAt() != null
            ? spec.getStartedAt() : clock.instant();

        if (backupName == null || backupName.isBlank()) {
            return markLogInterrupted(logName, null, -1L, startedAt,
                MSG_INCOMPLETE_OR_MISSING_BACKUP);
        }

        return reactiveClient.fetch(Backup.class, backupName)
            .map(java.util.Optional::of)
            .defaultIfEmpty(java.util.Optional.empty())
            .flatMap(optBackup -> optBackup
                .map(backup -> handleExistingBackup(
                    logName, spec, backup, startedAt, handledBackups))
                .orElseGet(() -> markLogInterrupted(
                    logName, null, -1L, startedAt, MSG_INCOMPLETE_OR_MISSING_BACKUP)));
    }

    private Mono<Void> handleExistingBackup(
        String logName,
        BackupUploadLog.Spec spec,
        Backup backup,
        Instant startedAt,
        Set<String> handledBackups) {

        String backupName = backup.getMetadata() != null ? backup.getMetadata().getName() : "";
        Backup.Status status = backup.getStatus();
        Backup.Phase phase = status != null ? status.getPhase() : null;
        String filename = status != null ? status.getFilename() : null;
        boolean deleting = backup.getMetadata() != null
            && backup.getMetadata().getDeletionTimestamp() != null;

        if (!deleting && phase == Backup.Phase.SUCCEEDED
            && filename != null && !filename.isBlank()) {
            Path localFile = BackupUploadOrchestrator.tryResolveSafeLocalPath(
                backupRootGetter.get(), filename);
            return Mono.fromCallable(() -> localFile != null && Files.isRegularFile(localFile)
                    ? Files.size(localFile) : -1L)
                .subscribeOn(Schedulers.boundedElastic())
                .flatMap(fileSize -> {
                    if (fileSize >= 0) {
                        String existingFilename = spec != null ? spec.getBackupFilename() : null;
                        String backfillFilename = (existingFilename == null || existingFilename.isBlank())
                            ? filename : null;
                        long backfillSize = (spec == null || spec.getFileSize() == null
                            || spec.getFileSize() <= 0) ? fileSize : -1L;
                        Mono<Void> markDispatchedMono = handledBackups.add(backupName)
                            ? markBackupDispatchedIfNeeded(backup)
                            : Mono.empty();
                        return markDispatchedMono
                            .then(markLogInterrupted(logName, backfillFilename, backfillSize,
                                startedAt, MSG_INTACT_LOCAL_FILE));
                    }
                    return cleanupIncompleteBackupAndFailLog(
                        backup, backupName, logName, startedAt, handledBackups);
                });
        }

        return cleanupIncompleteBackupAndFailLog(
            backup, backupName, logName, startedAt, handledBackups);
    }

    private Mono<Void> cleanupIncompleteBackupAndFailLog(
        Backup backup,
        String backupName,
        String logName,
        Instant startedAt,
        Set<String> handledBackups) {

        Mono<Void> deleteMono = Mono.empty();
        if (backup.getMetadata() != null
            && backup.getMetadata().getDeletionTimestamp() == null
            && handledBackups.add(backupName)) {
            log.info("Cleaning up incomplete local backup {} left behind before restart", backupName);
            deleteMono = reactiveClient.delete(backup)
                .onErrorResume(err -> {
                    log.warn("Failed to delete incomplete backup {} during recovery: {}",
                        backupName, SecretMasker.sanitize(err.getMessage()));
                    return Mono.empty();
                })
                .then();
        }
        return deleteMono.then(markLogInterrupted(
            logName, null, -1L, startedAt, MSG_INCOMPLETE_OR_MISSING_BACKUP));
    }

    private Mono<Void> markBackupDispatchedIfNeeded(Backup backup) {
        if (backup.getMetadata() == null) {
            return Mono.empty();
        }
        Map<String, String> annotations = backup.getMetadata().getAnnotations();
        if (annotations != null
            && "true".equals(annotations.get(BackupUploadReconciler.UPLOAD_DISPATCHED_ANNOTATION))) {
            return Mono.empty();
        }
        Map<String, String> updated = annotations != null
            ? new HashMap<>(annotations) : new HashMap<>();
        updated.put(BackupUploadReconciler.UPLOAD_DISPATCHED_ANNOTATION, "true");
        backup.getMetadata().setAnnotations(updated);
        return reactiveClient.update(backup)
            .onErrorResume(err -> {
                log.warn("Failed to mark backup {} as upload-dispatched during recovery: {}",
                    backup.getMetadata().getName(), SecretMasker.sanitize(err.getMessage()));
                return Mono.empty();
            })
            .then();
    }

    private Mono<Void> markLogInterrupted(
        String logName,
        String backfillFilename,
        long backfillSize,
        Instant startedAt,
        String errorMessage) {

        Instant finishedAt = clock.instant();
        long durationMs = Math.max(0L, Duration.between(startedAt, finishedAt).toMillis());
        return uploadLogService.updateLog(logName, spec -> {
            if (backfillFilename != null) {
                spec.setBackupFilename(backfillFilename);
            }
            if (backfillSize >= 0) {
                spec.setFileSize(backfillSize);
            }
            spec.setStatus(UploadStatus.FAILED);
            spec.setFinishedAt(finishedAt);
            spec.setDurationMs(durationMs);
            spec.setErrorCode(INTERRUPTED_ERROR_CODE);
            spec.setErrorMessage(errorMessage);
        }).then();
    }
}

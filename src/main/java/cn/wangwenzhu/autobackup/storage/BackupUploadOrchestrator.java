package cn.wangwenzhu.autobackup.storage;

import cn.wangwenzhu.autobackup.AutoBackupConfig;
import cn.wangwenzhu.autobackup.BaseConfigService;
import cn.wangwenzhu.autobackup.log.BackupUploadLog;
import cn.wangwenzhu.autobackup.log.UploadLogService;
import cn.wangwenzhu.autobackup.log.UploadStatus;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.web.reactive.function.client.WebClientRequestException;
import org.springframework.web.reactive.function.client.WebClientResponseException;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import run.halo.app.infra.BackupRootGetter;
import run.halo.app.migration.Backup;

/**
 * 多云备份上传统一编排器。
 * 集中收敛重试、Token 过期刷新、远端安全清理与日志落库，具体云厂商 Provider 只专注协议调用。
 * 多渠道并发执行时互相隔离，单个渠道失败仅记录该渠道日志，不影响其他渠道继续完成。
 */
@Slf4j
@Service
public class BackupUploadOrchestrator {

    public static final int DEFAULT_MAX_RETRIES = 1;
    public static final Duration DEFAULT_INITIAL_BACKOFF = Duration.ofSeconds(2);
    public static final int DEFAULT_MAX_TOKEN_REFRESH_RETRIES = 1;

    private final Map<StorageChannelType, BackupStorageProvider> providersByChannel;
    private final UploadLogService uploadLogService;
    private final BackupRootGetter backupRootGetter;
    private final Supplier<Mono<Integer>> maxLogCountSupplier;
    private final int maxRetries;
    private final Duration initialBackoff;
    private final int maxTokenRefreshRetries;
    private final UploadProgressHub progressHub;
    private final RemoteBackupRetentionCleaner retentionCleaner;
    private final Set<String> inFlightKeys = ConcurrentHashMap.newKeySet();
    private final ConcurrentHashMap<String, Disposable> activeDisposables = new ConcurrentHashMap<>();
    private final AtomicBoolean shuttingDown = new AtomicBoolean(false);

    @Autowired
    public BackupUploadOrchestrator(
        List<BackupStorageProvider> providers,
        UploadLogService uploadLogService,
        BackupRootGetter backupRootGetter,
        BaseConfigService baseConfigService,
        UploadProgressHub progressHub,
        RemoteBackupRetentionCleaner retentionCleaner) {
        this(providers, uploadLogService, backupRootGetter,
            () -> baseConfigService.getConfig().map(AutoBackupConfig::getMaxUploadLogCount),
            DEFAULT_MAX_RETRIES, DEFAULT_INITIAL_BACKOFF, DEFAULT_MAX_TOKEN_REFRESH_RETRIES,
            progressHub, retentionCleaner);
    }

    public BackupUploadOrchestrator(
        List<BackupStorageProvider> providers,
        UploadLogService uploadLogService,
        BackupRootGetter backupRootGetter,
        Supplier<Mono<Integer>> maxLogCountSupplier,
        int maxRetries,
        Duration initialBackoff,
        int maxTokenRefreshRetries,
        UploadProgressHub progressHub,
        RemoteBackupRetentionCleaner retentionCleaner) {
        this.providersByChannel = indexProviders(providers);
        this.uploadLogService = uploadLogService;
        this.backupRootGetter = backupRootGetter;
        this.maxLogCountSupplier = maxLogCountSupplier;
        this.maxRetries = Math.max(0, maxRetries);
        this.initialBackoff = initialBackoff != null ? initialBackoff : DEFAULT_INITIAL_BACKOFF;
        this.maxTokenRefreshRetries = Math.max(0, maxTokenRefreshRetries);
        this.progressHub = progressHub != null ? progressHub : new UploadProgressHub();
        this.retentionCleaner = retentionCleaner != null
            ? retentionCleaner : new RemoteBackupRetentionCleaner();
    }

    private static Map<StorageChannelType, BackupStorageProvider> indexProviders(
        List<BackupStorageProvider> providers) {
        if (providers == null || providers.isEmpty()) {
            return Map.of();
        }
        Map<StorageChannelType, BackupStorageProvider> map = new LinkedHashMap<>();
        for (BackupStorageProvider provider : providers) {
            if (provider == null) {
                continue;
            }
            StorageChannelType channel = provider.channelType();
            if (channel == null) {
                throw new IllegalStateException(
                    "BackupStorageProvider returned null channelType: "
                        + provider.getClass().getName());
            }
            BackupStorageProvider existing = map.putIfAbsent(channel, provider);
            if (existing != null) {
                throw new IllegalStateException(
                    "Duplicate BackupStorageProvider registered for channel " + channel
                        + ": " + existing.getClass().getName()
                        + " and " + provider.getClass().getName());
            }
        }
        return Collections.unmodifiableMap(map);
    }

    /**
     * 在 Halo Backup 刚创建、尚未完成 zip 打包前，为当前所有已启用存储渠道预创建 PENDING 日志。
     * backupFilename 留空，待打包完成后由 uploadBackup 复用并回填真实文件名与大小。
     */
    public Mono<List<BackupUploadLog>> preparePendingLogs(String backupName) {
        if (backupName == null || backupName.isBlank()) {
            return Mono.just(List.of());
        }
        String batchId = "batch-" + UUID.randomUUID().toString().substring(0, 8);
        return findEnabledProviders()
            .flatMap(enabledProviders -> {
                if (enabledProviders.isEmpty()) {
                    return Mono.just(List.<BackupUploadLog>of());
                }
                return Flux.fromIterable(enabledProviders)
                    .flatMap(provider -> uploadLogService.createLog(
                            batchId, backupName, "", 0L, provider.channelType())
                        .doOnSuccess(created -> {
                            if (created != null && created.getMetadata() != null) {
                                progressHub.publishCreated(
                                    created.getMetadata().getName(), UploadStatus.PENDING);
                            }
                        }))
                    .collectList();
            });
    }

    /**
     * 当 Halo 备份打包失败、超时或创建失败时，将对应预创建的 PENDING 日志收口为 FAILED，
     * 保留失败追溯记录并释放活跃状态，避免阻断本地旧备份清理。
     */
    public Mono<List<BackupUploadLog>> failPendingLogs(
        String backupName, String errorCode, String errorMessage) {
        if (backupName == null || backupName.isBlank()) {
            return Mono.just(List.of());
        }
        return findPendingLogsSafely(backupName)
            .flatMapMany(Flux::fromIterable)
            .flatMap(pendingLog -> failPendingLog(pendingLog, errorCode, errorMessage))
            .collectList();
    }

    /**
     * 在后台异步派发已完成备份的云端上传，并纳入编排器在途生命周期追踪（插件停用/升级时自动中断）。
     */
    public void dispatchBackupUploadAsync(Backup backup) {
        String backupName = backup != null && backup.getMetadata() != null
            && backup.getMetadata().getName() != null
            ? backup.getMetadata().getName() : "unknown";
        String taskId = "backup:" + backupName + ":" + UUID.randomUUID().toString().substring(0, 8);
        trackAsyncUpload(taskId, uploadBackup(backup)
            .doOnSuccess(results -> {
                if (results != null) {
                    log.info("Finished cloud upload dispatch for backup {}: {} channel(s)",
                        backupName, results.size());
                }
            }));
    }

    /**
     * 插件停用或热重载时立即取消所有在途异步上传任务，防止旧插件线程继续传输或与重启自愈产生写库竞态。
     */
    @PreDestroy
    public void shutdown() {
        shuttingDown.set(true);
        int cancelled = 0;
        for (Map.Entry<String, Disposable> entry : activeDisposables.entrySet()) {
            if (activeDisposables.remove(entry.getKey(), entry.getValue())) {
                entry.getValue().dispose();
                cancelled++;
            }
        }
        if (cancelled > 0) {
            log.info("Cancelled {} in-flight backup upload task(s) during shutdown", cancelled);
        }
    }

    private void trackAsyncUpload(String taskId, Mono<?> taskMono) {
        if (shuttingDown.get()) {
            log.info("Skip dispatching async upload {}: orchestrator is shutting down", taskId);
            return;
        }
        AtomicReference<Disposable> ref = new AtomicReference<>();
        Disposable disposable = taskMono
            .doFinally(sig -> {
                Disposable current = ref.get();
                if (current != null) {
                    activeDisposables.remove(taskId, current);
                } else {
                    activeDisposables.remove(taskId);
                }
            })
            .subscribeOn(Schedulers.boundedElastic())
            .subscribe(
                ignored -> { },
                err -> log.error("Unhandled error during async upload {}: {}",
                    taskId, SecretMasker.sanitize(err.getMessage()))
            );
        ref.set(disposable);
        if (!disposable.isDisposed()) {
            activeDisposables.put(taskId, disposable);
            if (shuttingDown.get() && activeDisposables.remove(taskId, disposable)) {
                disposable.dispose();
            }
        }
    }

    /**
     * 将已完成的备份归档并行分发给所有已启用的存储渠道。
     * 若打包阶段已预创建 PENDING 日志，则按渠道复用并回填真实文件名与大小；
     * 打包期间被禁用的渠道日志收口为 FAILED，新启用的渠道自动补建日志并上传。
     */
    public Mono<List<BackupUploadLog>> uploadBackup(Backup backup) {
        if (backup == null || backup.getMetadata() == null || backup.getStatus() == null
            || backup.getStatus().getFilename() == null
            || backup.getStatus().getFilename().isBlank()) {
            log.warn("Skip cloud upload: backup metadata or status filename is missing");
            return Mono.just(List.of());
        }

        String backupName = backup.getMetadata().getName();
        String filename = backup.getStatus().getFilename();
        Path localFile;
        try {
            localFile = resolveLocalBackupPath(filename);
        } catch (StorageException err) {
            log.warn("Skip cloud upload for backup {} due to unsafe filename {}: {}",
                backupName, filename, err.getMessage());
            return failPendingLogs(backupName, err.getErrorCode(), err.getMessage());
        }

        return Mono.zip(findEnabledProviders(), findPendingLogsSafely(backupName))
            .flatMap(tuple -> {
                List<BackupStorageProvider> enabledProviders = tuple.getT1();
                List<BackupUploadLog> pendingLogs = tuple.getT2();

                String batchId = resolveBatchId(pendingLogs);
                Set<StorageChannelType> enabledChannels = enabledProviders.stream()
                    .map(BackupStorageProvider::channelType)
                    .collect(Collectors.toSet());

                Map<StorageChannelType, BackupUploadLog> reusableByChannel =
                    new EnumMap<>(StorageChannelType.class);
                List<BackupUploadLog> disabledPendingLogs = new ArrayList<>();
                for (BackupUploadLog pendingLog : pendingLogs) {
                    StorageChannelType channel = pendingLog.getSpec() != null
                        ? pendingLog.getSpec().getChannel() : null;
                    if (channel != null && enabledChannels.contains(channel)
                        && !reusableByChannel.containsKey(channel)) {
                        reusableByChannel.put(channel, pendingLog);
                    } else {
                        disabledPendingLogs.add(pendingLog);
                    }
                }

                Mono<List<BackupUploadLog>> failDisabledMono = disabledPendingLogs.isEmpty()
                    ? Mono.just(List.of())
                    : Flux.fromIterable(disabledPendingLogs)
                        .flatMap(pendingLog -> failPendingLog(
                            pendingLog, "CHANNEL_DISABLED", "存储渠道已禁用，取消上传"))
                        .collectList();

                if (enabledProviders.isEmpty()) {
                    log.info("No cloud storage channels enabled; skipping upload for backup {}",
                        backupName);
                    return failDisabledMono;
                }

                log.info("Starting cloud backup upload batch={} backup={} filename={} channels={}",
                    batchId, backupName, filename,
                    enabledProviders.stream().map(BackupStorageProvider::channelType).toList());

                Mono<List<BackupUploadLog>> uploadsMono = Flux.fromIterable(enabledProviders)
                    .flatMap(provider -> uploadToSingleChannel(
                        batchId, backupName, filename, localFile, provider,
                        reusableByChannel.get(provider.channelType())))
                    .collectList();

                return Mono.zip(uploadsMono, failDisabledMono)
                    .map(results -> {
                        List<BackupUploadLog> combined = new ArrayList<>(results.getT1());
                        combined.addAll(results.getT2());
                        return combined;
                    })
                    .flatMap(results -> trimLogsFromSettings().thenReturn(results));
            });
    }

    private Mono<List<BackupStorageProvider>> findEnabledProviders() {
        return Flux.fromIterable(providersByChannel.values())
            .filterWhen(provider -> provider.isEnabled()
                .onErrorResume(err -> {
                    log.warn("Failed to check enabled state for channel {}: {}",
                        provider.channelType(), SecretMasker.sanitize(err.getMessage()));
                    return Mono.just(false);
                }))
            .collectList();
    }

    private Mono<List<BackupUploadLog>> findPendingLogsSafely(String backupName) {
        Mono<List<BackupUploadLog>> mono = uploadLogService.findPendingLogsByBackupName(backupName);
        return mono != null ? mono.defaultIfEmpty(List.of()) : Mono.just(List.of());
    }

    private static String resolveBatchId(List<BackupUploadLog> pendingLogs) {
        if (pendingLogs != null) {
            for (BackupUploadLog pendingLog : pendingLogs) {
                if (pendingLog.getSpec() != null && pendingLog.getSpec().getBatchId() != null
                    && !pendingLog.getSpec().getBatchId().isBlank()) {
                    return pendingLog.getSpec().getBatchId();
                }
            }
        }
        return "batch-" + UUID.randomUUID().toString().substring(0, 8);
    }

    private Mono<BackupUploadLog> failPendingLog(
        BackupUploadLog pendingLog, String errorCode, String errorMessage) {
        if (pendingLog == null || pendingLog.getMetadata() == null
            || pendingLog.getMetadata().getName() == null) {
            return Mono.empty();
        }
        String logName = pendingLog.getMetadata().getName();
        Instant startedAt = pendingLog.getSpec() != null && pendingLog.getSpec().getStartedAt() != null
            ? pendingLog.getSpec().getStartedAt()
            : Instant.now();
        Instant finishedAt = Instant.now();
        long durationMs = Math.max(0L, Duration.between(startedAt, finishedAt).toMillis());
        String sanitizedMsg = SecretMasker.sanitize(
            errorMessage != null ? errorMessage : "备份上传已取消");

        return uploadLogService.updateLog(logName, spec -> {
            spec.setStatus(UploadStatus.FAILED);
            spec.setFinishedAt(finishedAt);
            spec.setDurationMs(durationMs);
            spec.setErrorCode(errorCode);
            spec.setErrorMessage(sanitizedMsg);
        }).doFinally(sig -> progressHub.publishCompleted(logName, UploadStatus.FAILED));
    }

    private record RetryContext(
        String backupName,
        String backupFilename,
        Path localFile,
        long fileSize,
        BackupStorageProvider provider,
        String retryBatchId,
        String inFlightKey
    ) {
    }

    /**
     * 对单条 FAILED 记录发起异步重传：
     * 同步完成状态、本地文件与并发互斥校验，立即落库并返回 UPLOADING 记录，
     * 实际分片上传在后台异步执行，避免前端阻塞或反代超时。
     */
    public Mono<BackupUploadLog> retryUpload(String logName) {
        return prepareRetry(logName)
            .flatMap(ctx -> {
                Instant startedAt = Instant.now();
                AtomicBoolean asyncDispatched = new AtomicBoolean(false);
                return uploadLogService.createLog(
                        ctx.retryBatchId(), ctx.backupName(), ctx.backupFilename(),
                        ctx.fileSize(), ctx.provider().channelType())
                    .flatMap(created -> uploadLogService.updateLog(
                        created.getMetadata().getName(),
                        spec -> {
                            spec.setStatus(UploadStatus.UPLOADING);
                            spec.setStartedAt(startedAt);
                        }))
                    .doOnSuccess(uploadingLog -> {
                        if (uploadingLog == null) {
                            return;
                        }
                        String newLogName = uploadingLog.getMetadata().getName();
                        progressHub.publishCreated(newLogName, UploadStatus.UPLOADING);
                        log.info("Dispatched async retry upload log={} batch={} backup={} channel={}",
                            newLogName, ctx.retryBatchId(), ctx.backupName(),
                            ctx.provider().channelType());
                        asyncDispatched.set(true);
                        trackAsyncUpload("retry:" + newLogName,
                            runUploadForLog(newLogName, ctx.retryBatchId(), ctx.backupFilename(),
                                ctx.localFile(), ctx.provider(), startedAt)
                                .flatMap(result -> trimLogsFromSettings().thenReturn(result))
                                .doFinally(sig -> inFlightKeys.remove(ctx.inFlightKey())));
                    })
                    .doFinally(sig -> {
                        if (!asyncDispatched.get()) {
                            inFlightKeys.remove(ctx.inFlightKey());
                        }
                    });
            });
    }

    private Mono<RetryContext> prepareRetry(String logName) {
        return uploadLogService.findByName(logName)
            .switchIfEmpty(Mono.error(
                StorageException.nonRetryable("LOG_NOT_FOUND", "上传日志记录不存在: " + logName)))
            .flatMap(existing -> {
                BackupUploadLog.Spec spec = existing.getSpec();
                if (spec == null || spec.getStatus() != UploadStatus.FAILED) {
                    return Mono.error(StorageException.nonRetryable("INVALID_STATUS",
                        "仅支持对失败（FAILED）状态的记录触发重新上传"));
                }
                if (spec.getBackupFilename() == null || spec.getBackupFilename().isBlank()) {
                    return Mono.error(StorageException.nonRetryable(
                        "LOCAL_FILE_NOT_FOUND",
                        "该记录尚未生成本地备份文件，无法重新上传"));
                }
                Path localFile;
                try {
                    localFile = resolveLocalBackupPath(spec.getBackupFilename());
                } catch (StorageException err) {
                    return Mono.error(err);
                }
                return Mono.fromCallable(() -> Files.isRegularFile(localFile)
                        ? Files.size(localFile) : -1L)
                    .subscribeOn(Schedulers.boundedElastic())
                    .flatMap(fileSize -> {
                        if (fileSize < 0) {
                            return Mono.error(StorageException.nonRetryable(
                                "LOCAL_FILE_NOT_FOUND",
                                "对应本地备份文件已被清理或不存在，无法重新上传: "
                                    + spec.getBackupFilename()));
                        }
                        BackupStorageProvider provider = providersByChannel.get(spec.getChannel());
                        if (provider == null) {
                            return Mono.error(StorageException.nonRetryable(
                                "PROVIDER_NOT_FOUND",
                                "未找到存储渠道对应的实现: " + spec.getChannel()));
                        }
                        long maxSize = provider.maxFileSizeBytes();
                        if (fileSize > maxSize) {
                            return Mono.error(StorageException.nonRetryable(
                                "FILE_TOO_LARGE",
                                String.format("备份文件大小 (%d bytes) 超过 %s 单文件上限 (%d bytes)",
                                    fileSize, provider.channelType().getDisplayName(), maxSize)));
                        }
                        String key = inFlightKey(spec.getBackupName(), spec.getChannel());
                        if (!inFlightKeys.add(key)) {
                            return Mono.error(StorageException.nonRetryable(
                                "UPLOAD_ALREADY_IN_PROGRESS",
                                "该备份正在上传中，请勿重复提交"));
                        }
                        return uploadLogService.hasActiveUpload(
                                spec.getBackupName(), spec.getChannel())
                            .defaultIfEmpty(false)
                            .flatMap(active -> {
                                if (Boolean.TRUE.equals(active)) {
                                    inFlightKeys.remove(key);
                                    return Mono.error(StorageException.nonRetryable(
                                        "UPLOAD_ALREADY_IN_PROGRESS",
                                        "该备份正在上传中，请勿重复提交"));
                                }
                                String retryBatchId =
                                    "retry-" + UUID.randomUUID().toString().substring(0, 8);
                                return Mono.just(new RetryContext(
                                    spec.getBackupName(),
                                    spec.getBackupFilename(),
                                    localFile,
                                    fileSize,
                                    provider,
                                    retryBatchId,
                                    key
                                ));
                            })
                            .doOnCancel(() -> inFlightKeys.remove(key))
                            .doOnError(err -> inFlightKeys.remove(key));
                    });
            });
    }

    private static String inFlightKey(String backupName, StorageChannelType channel) {
        return (backupName != null ? backupName : "") + "::" + (channel != null ? channel.name() : "");
    }

    private Path resolveLocalBackupPath(String filename) {
        Path resolved = tryResolveSafeLocalPath(backupRootGetter.get(), filename);
        if (resolved == null) {
            throw StorageException.nonRetryable("INVALID_BACKUP_FILENAME",
                "非法的本地备份文件名: " + filename);
        }
        return resolved;
    }

    /**
     * 解析并校验本地备份路径位于 backupRoot 目录之内，防止异常文件名引发路径穿越。
     */
    public static Path tryResolveSafeLocalPath(Path backupRoot, String filename) {
        if (backupRoot == null || filename == null || filename.isBlank()) {
            return null;
        }
        try {
            Path normalizedRoot = backupRoot.toAbsolutePath().normalize();
            Path resolved = normalizedRoot.resolve(filename).normalize();
            if (!resolved.startsWith(normalizedRoot) || resolved.equals(normalizedRoot)) {
                return null;
            }
            return resolved;
        } catch (Exception ignored) {
            return null;
        }
    }

    public static String resolveRemoteFilename(String originalFilename) {
        if (originalFilename == null || originalFilename.isBlank()) {
            return "halo-autobackup-unknown.zip";
        }
        if (originalFilename.startsWith("halo-backup-")
            || originalFilename.startsWith("halo-autobackup-")) {
            return originalFilename;
        }
        return "halo-autobackup-" + originalFilename;
    }

    private Mono<BackupUploadLog> uploadToSingleChannel(
        String batchId,
        String backupName,
        String backupFilename,
        Path localFile,
        BackupStorageProvider provider,
        BackupUploadLog existingPendingLog) {

        String key = inFlightKey(backupName, provider.channelType());
        if (!inFlightKeys.add(key)) {
            log.info("Skip duplicate upload for backup {} on channel {}: already in progress",
                backupName, provider.channelType());
            return Mono.empty();
        }

        Instant startedAt = Instant.now();

        return Mono.fromCallable(() -> Files.isRegularFile(localFile) ? Files.size(localFile) : -1L)
            .subscribeOn(Schedulers.boundedElastic())
            .flatMap(fileSize -> {
                Mono<BackupUploadLog> logRecordMono = existingPendingLog != null
                    ? Mono.just(existingPendingLog)
                    : uploadLogService.createLog(
                        batchId, backupName, backupFilename, Math.max(fileSize, 0L),
                        provider.channelType());

                return logRecordMono.flatMap(logRecord -> {
                    String logName = logRecord.getMetadata().getName();
                    AtomicInteger retryCounter = new AtomicInteger(0);
                    long safeSize = Math.max(fileSize, 0L);

                    if (fileSize < 0) {
                        return markFailed(logName, backupFilename, safeSize,
                            startedAt, retryCounter.get(),
                            StorageException.nonRetryable("LOCAL_FILE_NOT_FOUND",
                                "本地备份文件不存在: " + backupFilename))
                            .doFinally(sig -> progressHub.publishCompleted(
                                logName, UploadStatus.FAILED));
                    }

                    long maxSize = provider.maxFileSizeBytes();
                    if (fileSize > maxSize) {
                        return markFailed(logName, backupFilename, safeSize,
                            startedAt, retryCounter.get(),
                            StorageException.nonRetryable("FILE_TOO_LARGE",
                                String.format("备份文件大小 (%d bytes) 超过 %s 单文件上限 (%d bytes)",
                                    fileSize, provider.channelType().getDisplayName(), maxSize)))
                            .doFinally(sig -> progressHub.publishCompleted(
                                logName, UploadStatus.FAILED));
                    }

                    return uploadLogService.updateLog(logName, spec -> {
                        spec.setBackupFilename(backupFilename);
                        spec.setFileSize(safeSize);
                        spec.setStatus(UploadStatus.UPLOADING);
                        spec.setStartedAt(startedAt);
                    })
                        .doOnSuccess(ignored ->
                            progressHub.publishCreated(logName, UploadStatus.UPLOADING))
                        .then(runUploadForLog(logName, batchId, backupFilename, localFile,
                            provider, startedAt));
                });
            })
            .doFinally(sig -> inFlightKeys.remove(key))
            .onErrorResume(err -> {
                log.error("Unexpected failure while recording upload log for channel {} backup {}: {}",
                    provider.channelType(), backupName, SecretMasker.sanitize(err.getMessage()));
                BackupUploadLog fallback = new BackupUploadLog();
                fallback.getSpec().setBatchId(batchId);
                fallback.getSpec().setBackupName(backupName);
                fallback.getSpec().setBackupFilename(backupFilename);
                fallback.getSpec().setChannel(provider.channelType());
                fallback.getSpec().setStatus(UploadStatus.FAILED);
                fallback.getSpec().setErrorCode(extractErrorCode(err));
                fallback.getSpec().setErrorMessage(SecretMasker.sanitize(err.getMessage()));
                return Mono.just(fallback);
            });
    }

    private Mono<BackupUploadLog> runUploadForLog(
        String logName,
        String batchId,
        String backupFilename,
        Path localFile,
        BackupStorageProvider provider,
        Instant startedAt) {
        AtomicInteger retryCounter = new AtomicInteger(0);
        String remoteFilename = resolveRemoteFilename(backupFilename);
        return executeWithRetry(provider, localFile, remoteFilename, logName, retryCounter, 0, 0)
            .flatMap(uploadResult -> retentionCleaner.cleanup(provider, remoteFilename)
                .flatMap(cleanedCount -> {
                    Instant finishedAt = Instant.now();
                    long durationMs = Math.max(0L, Duration.between(startedAt, finishedAt).toMillis());
                    log.info("Cloud backup upload succeeded batch={} channel={} "
                            + "remotePath={} retries={} durationMs={} cleaned={}",
                        batchId, provider.channelType(), uploadResult.remotePath(),
                        retryCounter.get(), durationMs, cleanedCount);
                    return uploadLogService.updateLog(logName, spec -> {
                        spec.setStatus(UploadStatus.SUCCESS);
                        spec.setRemotePath(uploadResult.remotePath());
                        spec.setFileSize(uploadResult.fileSize());
                        spec.setRetryCount(retryCounter.get());
                        spec.setFinishedAt(finishedAt);
                        spec.setDurationMs(durationMs);
                        spec.setCleanedRemoteCount(cleanedCount);
                        spec.setErrorCode(null);
                        spec.setErrorMessage(null);
                    }).doOnSuccess(ignored ->
                        progressHub.publishCompleted(logName, UploadStatus.SUCCESS));
                }))
            .onErrorResume(err -> markFailed(logName, startedAt, retryCounter.get(), err)
                .doFinally(sig -> progressHub.publishCompleted(logName, UploadStatus.FAILED)));
    }

    private Mono<StorageUploadResult> executeWithRetry(
        BackupStorageProvider provider,
        Path localFile,
        String remoteFilename,
        String logName,
        AtomicInteger retryCounter,
        int transientAttempt,
        int tokenRefreshAttempt) {

        UploadRequest request = new UploadRequest(
            localFile, remoteFilename, progress -> progressHub.publishProgress(logName, progress));
        return provider.upload(request)
            .onErrorResume(err -> {
                if (err instanceof StorageException se && se.isTokenExpired()
                    && tokenRefreshAttempt < maxTokenRefreshRetries) {
                    int currentRetry = retryCounter.incrementAndGet();
                    log.warn("Token expired on channel {} (refresh attempt {}/{}), refreshing...",
                        provider.channelType(), tokenRefreshAttempt + 1, maxTokenRefreshRetries);
                    return uploadLogService.updateLog(logName,
                            spec -> spec.setRetryCount(currentRetry))
                        .then(provider.refreshCredentials())
                        .then(executeWithRetry(provider, localFile, remoteFilename, logName,
                            retryCounter, transientAttempt, tokenRefreshAttempt + 1));
                }

                if (isTransientRetryable(err) && transientAttempt < maxRetries) {
                    int currentRetry = retryCounter.incrementAndGet();
                    Duration delay = initialBackoff.multipliedBy(1L << transientAttempt);
                    log.warn("Transient error on channel {} (retry {}/{} after {}ms): {}",
                        provider.channelType(), transientAttempt + 1, maxRetries,
                        delay.toMillis(), SecretMasker.sanitize(err.getMessage()));
                    return uploadLogService.updateLog(logName,
                            spec -> spec.setRetryCount(currentRetry))
                        .then(Mono.delay(delay))
                        .then(executeWithRetry(provider, localFile, remoteFilename, logName,
                            retryCounter, transientAttempt + 1, tokenRefreshAttempt));
                }

                return Mono.error(err);
            });
    }

    private Mono<BackupUploadLog> markFailed(String logName, Instant startedAt, int retries,
        Throwable err) {
        return markFailed(logName, null, -1L, startedAt, retries, err);
    }

    private Mono<BackupUploadLog> markFailed(String logName, String backupFilename,
        long fileSize, Instant startedAt, int retries, Throwable err) {
        Instant finishedAt = Instant.now();
        long durationMs = Math.max(0L, Duration.between(startedAt, finishedAt).toMillis());
        String errorCode = extractErrorCode(err);
        String sanitizedMsg = SecretMasker.sanitize(
            err.getMessage() != null ? err.getMessage() : err.getClass().getSimpleName());

        log.error("Cloud backup upload failed log={} retries={} errorCode={} message={}",
            logName, retries, errorCode, sanitizedMsg);

        return uploadLogService.updateLog(logName, spec -> {
            if (backupFilename != null) {
                spec.setBackupFilename(backupFilename);
            }
            if (fileSize >= 0) {
                spec.setFileSize(fileSize);
            }
            spec.setStatus(UploadStatus.FAILED);
            spec.setRetryCount(retries);
            spec.setFinishedAt(finishedAt);
            spec.setDurationMs(durationMs);
            spec.setErrorCode(errorCode);
            spec.setErrorMessage(sanitizedMsg);
        });
    }

    private Mono<Integer> trimLogsFromSettings() {
        return maxLogCountSupplier.get()
            .defaultIfEmpty(UploadLogService.DEFAULT_MAX_LOG_COUNT)
            .onErrorReturn(UploadLogService.DEFAULT_MAX_LOG_COUNT)
            .flatMap(uploadLogService::trimLogsIfNeeded)
            .onErrorReturn(0);
    }

    private boolean isTransientRetryable(Throwable err) {
        return switch (err) {
            case StorageException se -> se.isRetryable();
            case WebClientResponseException wcre -> {
                int code = wcre.getStatusCode().value();
                yield code == 429 || (code >= 500 && code < 600);
            }
            case WebClientRequestException ignored -> true;
            case IOException ignored -> true;
            case TimeoutException ignored -> true;
            default -> false;
        };
    }

    private String extractErrorCode(Throwable err) {
        return switch (err) {
            case StorageException se when se.getErrorCode() != null -> se.getErrorCode();
            case WebClientResponseException wcre -> "HTTP_" + wcre.getStatusCode().value();
            default -> err.getClass().getSimpleName();
        };
    }
}

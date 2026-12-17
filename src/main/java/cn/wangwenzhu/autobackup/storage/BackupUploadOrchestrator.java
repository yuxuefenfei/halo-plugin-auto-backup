package cn.wangwenzhu.autobackup.storage;

import cn.wangwenzhu.autobackup.AutoBackupConfig;
import cn.wangwenzhu.autobackup.BaseConfigService;
import cn.wangwenzhu.autobackup.log.BackupUploadLog;
import cn.wangwenzhu.autobackup.log.UploadLogService;
import cn.wangwenzhu.autobackup.log.UploadStatus;
import java.io.IOException;
import java.net.SocketTimeoutException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.web.reactive.function.client.WebClientRequestException;
import org.springframework.web.reactive.function.client.WebClientResponseException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import run.halo.app.infra.BackupRootGetter;
import run.halo.app.migration.Backup;

/**
 * Unified cloud backup upload orchestrator.
 * Handles multi-channel parallel isolation, finite exponential-backoff retries,
 * token-expiry refresh retries, post-success safe remote cleanup, and upload log persistence.
 */
@Slf4j
@Service
public class BackupUploadOrchestrator {

    public static final Pattern SAFE_BACKUP_FILE_PATTERN =
        Pattern.compile("^(halo-backup-|halo-autobackup-).*\\.zip$");

    public static final int DEFAULT_MAX_RETRIES = 3;
    public static final Duration DEFAULT_INITIAL_BACKOFF = Duration.ofSeconds(2);
    public static final int DEFAULT_MAX_TOKEN_REFRESH_RETRIES = 1;

    private final List<BackupStorageProvider> providers;
    private final UploadLogService uploadLogService;
    private final BackupRootGetter backupRootGetter;
    private final Supplier<Mono<Integer>> maxLogCountSupplier;
    private final int maxRetries;
    private final Duration initialBackoff;
    private final int maxTokenRefreshRetries;

    @Autowired
    public BackupUploadOrchestrator(
        List<BackupStorageProvider> providers,
        UploadLogService uploadLogService,
        BackupRootGetter backupRootGetter,
        BaseConfigService baseConfigService) {
        this(providers, uploadLogService, backupRootGetter,
            () -> baseConfigService.getConfig().map(AutoBackupConfig::getMaxUploadLogCount),
            DEFAULT_MAX_RETRIES, DEFAULT_INITIAL_BACKOFF, DEFAULT_MAX_TOKEN_REFRESH_RETRIES);
    }

    public BackupUploadOrchestrator(
        List<BackupStorageProvider> providers,
        UploadLogService uploadLogService,
        BackupRootGetter backupRootGetter,
        Supplier<Mono<Integer>> maxLogCountSupplier,
        int maxRetries,
        Duration initialBackoff,
        int maxTokenRefreshRetries) {
        this.providers = providers != null ? providers : List.of();
        this.uploadLogService = uploadLogService;
        this.backupRootGetter = backupRootGetter;
        this.maxLogCountSupplier = maxLogCountSupplier;
        this.maxRetries = Math.max(0, maxRetries);
        this.initialBackoff = initialBackoff != null ? initialBackoff : DEFAULT_INITIAL_BACKOFF;
        this.maxTokenRefreshRetries = Math.max(0, maxTokenRefreshRetries);
    }

    /**
     * Dispatches a completed Halo Backup archive to all enabled storage channels in parallel.
     * Failures in one channel are isolated and never block other channels.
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
        Path localFile = resolveLocalBackupPath(filename);
        String batchId = "batch-" + UUID.randomUUID().toString().substring(0, 8);

        return Flux.fromIterable(providers)
            .filterWhen(provider -> provider.isEnabled()
                .onErrorResume(err -> {
                    log.warn("Failed to check enabled state for channel {}: {}",
                        provider.channelType(), SecretMasker.sanitize(err.getMessage()));
                    return Mono.just(false);
                }))
            .collectList()
            .flatMap(enabledProviders -> {
                if (enabledProviders.isEmpty()) {
                    log.debug("No cloud storage channels enabled; skipping upload for backup {}",
                        backupName);
                    return Mono.just(List.<BackupUploadLog>of());
                }
                log.info("Starting cloud backup upload batch={} backup={} filename={} channels={}",
                    batchId, backupName, filename,
                    enabledProviders.stream().map(BackupStorageProvider::channelType).toList());

                return Flux.fromIterable(enabledProviders)
                    .flatMap(provider -> uploadToSingleChannel(
                        batchId, backupName, filename, localFile, provider))
                    .collectList()
                    .flatMap(results -> trimLogsFromSettings().thenReturn(results));
            });
    }

    /**
     * Retries a single FAILED upload log record after verifying the local archive still exists.
     */
    public Mono<BackupUploadLog> retryUpload(String logName) {
        return uploadLogService.findByName(logName)
            .switchIfEmpty(Mono.error(
                StorageException.nonRetryable("LOG_NOT_FOUND", "上传日志记录不存在: " + logName)))
            .flatMap(existing -> {
                BackupUploadLog.Spec spec = existing.getSpec();
                if (spec == null || spec.getStatus() != UploadStatus.FAILED) {
                    return Mono.error(StorageException.nonRetryable("INVALID_STATUS",
                        "仅支持对失败（FAILED）状态的记录触发重新上传"));
                }
                Path localFile = resolveLocalBackupPath(spec.getBackupFilename());
                return Mono.fromCallable(() -> Files.isRegularFile(localFile))
                    .subscribeOn(Schedulers.boundedElastic())
                    .flatMap(exists -> {
                        if (!exists) {
                            return Mono.error(StorageException.nonRetryable(
                                "LOCAL_FILE_NOT_FOUND",
                                "对应本地备份文件已被清理或不存在，无法重新上传: "
                                    + spec.getBackupFilename()));
                        }
                        BackupStorageProvider provider = providers.stream()
                            .filter(p -> p.channelType() == spec.getChannel())
                            .findFirst()
                            .orElse(null);
                        if (provider == null) {
                            return Mono.error(StorageException.nonRetryable(
                                "PROVIDER_NOT_FOUND",
                                "未找到存储渠道对应的实现: " + spec.getChannel()));
                        }
                        String retryBatchId =
                            "retry-" + UUID.randomUUID().toString().substring(0, 8);
                        return uploadToSingleChannel(
                            retryBatchId, spec.getBackupName(), spec.getBackupFilename(),
                            localFile, provider)
                            .flatMap(result -> trimLogsFromSettings().thenReturn(result));
                    });
            });
    }

    public boolean isLocalBackupFileExists(String filename) {
        if (filename == null || filename.isBlank()) {
            return false;
        }
        return Files.isRegularFile(resolveLocalBackupPath(filename));
    }

    public Path resolveLocalBackupPath(String filename) {
        return backupRootGetter.get().resolve(filename);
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
        BackupStorageProvider provider) {

        Instant startedAt = Instant.now();
        String remoteFilename = resolveRemoteFilename(backupFilename);

        return Mono.fromCallable(() -> Files.isRegularFile(localFile) ? Files.size(localFile) : -1L)
            .subscribeOn(Schedulers.boundedElastic())
            .flatMap(fileSize -> uploadLogService.createLog(
                batchId, backupName, backupFilename, Math.max(fileSize, 0L),
                provider.channelType())
                .flatMap(createdLog -> {
                    String logName = createdLog.getMetadata().getName();
                    AtomicInteger retryCounter = new AtomicInteger(0);

                    if (fileSize < 0) {
                        return markFailed(logName, startedAt, retryCounter.get(),
                            StorageException.nonRetryable("LOCAL_FILE_NOT_FOUND",
                                "本地备份文件不存在: " + backupFilename));
                    }

                    long maxSize = provider.maxFileSizeBytes();
                    if (fileSize > maxSize) {
                        return markFailed(logName, startedAt, retryCounter.get(),
                            StorageException.nonRetryable("FILE_TOO_LARGE",
                                String.format("备份文件大小 (%d bytes) 超过 %s 单文件上限 (%d bytes)",
                                    fileSize, provider.channelType().getDisplayName(), maxSize)));
                    }

                    return uploadLogService.updateLog(logName, spec -> {
                        spec.setStatus(UploadStatus.UPLOADING);
                        spec.setStartedAt(startedAt);
                    })
                        .then(executeWithRetry(provider, localFile, remoteFilename, logName,
                            retryCounter, 0, 0))
                        .flatMap(uploadResult -> cleanupOldRemoteBackups(provider, remoteFilename)
                            .flatMap(cleanedCount -> {
                                Instant finishedAt = Instant.now();
                                long durationMs = Duration.between(startedAt, finishedAt).toMillis();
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
                                });
                            }))
                        .onErrorResume(err -> markFailed(logName, startedAt, retryCounter.get(), err));
                }))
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

    private Mono<StorageUploadResult> executeWithRetry(
        BackupStorageProvider provider,
        Path localFile,
        String remoteFilename,
        String logName,
        AtomicInteger retryCounter,
        int transientAttempt,
        int tokenRefreshAttempt) {

        return provider.uploadFile(localFile, remoteFilename)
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

    /**
     * Safely cleans up old remote backups ONLY after the current upload succeeded.
     * Strictly matches plugin backup naming convention and never deletes the just-uploaded file.
     */
    Mono<Integer> cleanupOldRemoteBackups(BackupStorageProvider provider,
        String justUploadedFilename) {
        return provider.getRetentionPolicy()
            .defaultIfEmpty(RetentionPolicy.none())
            .flatMap(policy -> {
                if (policy.mode() == null || policy.mode() == RetentionPolicy.RetentionMode.NONE) {
                    return Mono.just(0);
                }
                return provider.listBackupFiles()
                    .flatMap(files -> {
                        List<RemoteBackupFile> matchedBackups = files.stream()
                            .filter(f -> f != null && f.name() != null
                                && SAFE_BACKUP_FILE_PATTERN.matcher(f.name()).matches())
                            .sorted(Comparator.comparing(
                                (RemoteBackupFile f) -> f.modifiedAt() != null
                                    ? f.modifiedAt() : Instant.EPOCH).reversed())
                            .toList();

                        List<RemoteBackupFile> toDelete;
                        if (policy.mode() == RetentionPolicy.RetentionMode.COUNT) {
                            int keepCount = Math.max(1, policy.maxCount());
                            toDelete = matchedBackups.stream()
                                .skip(keepCount)
                                .filter(f -> !f.name().equals(justUploadedFilename))
                                .toList();
                        } else {
                            Instant cutoff = Instant.now()
                                .minus(Duration.ofDays(Math.max(1, policy.maxDays())));
                            toDelete = matchedBackups.stream()
                                .filter(f -> !f.name().equals(justUploadedFilename))
                                .filter(f -> f.modifiedAt() != null
                                    && f.modifiedAt().isBefore(cutoff))
                                .toList();
                        }

                        if (toDelete.isEmpty()) {
                            return Mono.just(0);
                        }

                        return Flux.fromIterable(toDelete)
                            .concatMap(file -> provider.deleteRemoteFile(file.path())
                                .thenReturn(1)
                                .onErrorResume(err -> {
                                    log.warn("Failed to delete old remote backup {} on {}: {}",
                                        file.path(), provider.channelType(),
                                        SecretMasker.sanitize(err.getMessage()));
                                    return Mono.just(0);
                                }))
                            .reduce(0, Integer::sum);
                    })
                    .onErrorResume(err -> {
                        log.warn("Remote backup cleanup skipped due to list error on {}: {}",
                            provider.channelType(), SecretMasker.sanitize(err.getMessage()));
                        return Mono.just(0);
                    });
            });
    }

    private Mono<BackupUploadLog> markFailed(String logName, Instant startedAt, int retries,
        Throwable err) {
        Instant finishedAt = Instant.now();
        long durationMs = Duration.between(startedAt, finishedAt).toMillis();
        String errorCode = extractErrorCode(err);
        String sanitizedMsg = SecretMasker.sanitize(
            err.getMessage() != null ? err.getMessage() : err.getClass().getSimpleName());

        log.error("Cloud backup upload failed log={} retries={} errorCode={} message={}",
            logName, retries, errorCode, sanitizedMsg);

        return uploadLogService.updateLog(logName, spec -> {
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
        if (err instanceof StorageException se) {
            return se.isRetryable();
        }
        if (err instanceof WebClientResponseException wcre) {
            int code = wcre.getStatusCode().value();
            return code == 429 || (code >= 500 && code < 600);
        }
        return err instanceof WebClientRequestException
            || err instanceof IOException
            || err instanceof TimeoutException
            || err instanceof SocketTimeoutException;
    }

    private String extractErrorCode(Throwable err) {
        if (err instanceof StorageException se && se.getErrorCode() != null) {
            return se.getErrorCode();
        }
        if (err instanceof WebClientResponseException wcre) {
            return "HTTP_" + wcre.getStatusCode().value();
        }
        return err.getClass().getSimpleName();
    }
}

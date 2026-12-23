package cn.wangwenzhu.autobackup.log;

import cn.wangwenzhu.autobackup.storage.SecretMasker;
import cn.wangwenzhu.autobackup.storage.StorageChannelType;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;
import reactor.util.retry.Retry;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ListResult;
import run.halo.app.extension.Metadata;
import run.halo.app.extension.PageRequestImpl;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.extension.index.query.Condition;
import run.halo.app.extension.index.query.Queries;

/**
 * 上传日志 Extension 的持久化与滚动裁剪服务。
 * 统一在写入前对 errorMessage 脱敏，确保即使异常信息里带了 Token 或密钥也不会落库到后台列表。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class UploadLogService {

    public static final int DEFAULT_MAX_LOG_COUNT = 200;

    private final ReactiveExtensionClient client;

    public Mono<BackupUploadLog> createLog(String batchId, String backupName,
        String backupFilename, long fileSize, StorageChannelType channel) {
        return createLog(batchId, backupName, backupFilename, fileSize, channel,
            UploadStatus.PENDING, Instant.now());
    }

    public Mono<BackupUploadLog> createLog(String batchId, String backupName,
        String backupFilename, long fileSize, StorageChannelType channel,
        UploadStatus initialStatus, Instant startedAt) {
        BackupUploadLog record = new BackupUploadLog();
        Metadata metadata = new Metadata();
        metadata.setName("upload-log-" + UUID.randomUUID().toString().replace("-", ""));
        record.setMetadata(metadata);

        BackupUploadLog.Spec spec = new BackupUploadLog.Spec();
        spec.setBatchId(batchId);
        spec.setBackupName(backupName);
        spec.setBackupFilename(backupFilename);
        spec.setFileSize(fileSize);
        spec.setChannel(channel);
        spec.setStatus(initialStatus != null ? initialStatus : UploadStatus.PENDING);
        spec.setRetryCount(0);
        spec.setStartedAt(startedAt != null ? startedAt : Instant.now());
        spec.setCleanedRemoteCount(0);
        record.setSpec(spec);

        return client.create(record);
    }

    public Mono<BackupUploadLog> updateLog(String name, Consumer<BackupUploadLog.Spec> mutator) {
        return Mono.defer(() -> client.fetch(BackupUploadLog.class, name)
                .flatMap(existing -> {
                    if (existing.getSpec() == null) {
                        existing.setSpec(new BackupUploadLog.Spec());
                    }
                    mutator.accept(existing.getSpec());
                    if (existing.getSpec().getErrorMessage() != null) {
                        existing.getSpec().setErrorMessage(
                            SecretMasker.sanitize(existing.getSpec().getErrorMessage()));
                    }
                    return client.update(existing);
                }))
            .retryWhen(Retry.backoff(2, Duration.ofMillis(50))
                .filter(OptimisticLockingFailureException.class::isInstance)
                .onRetryExhaustedThrow((spec, signal) -> signal.failure()));
    }

    public Mono<BackupUploadLog> findByName(String name) {
        return client.fetch(BackupUploadLog.class, name);
    }

    public Mono<ListResult<BackupUploadLog>> listLogs(StorageChannelType channel,
        UploadStatus status, int page, int size) {
        int safePage = Math.max(1, page);
        int safeSize = Math.min(Math.max(1, size), 100);

        List<Condition> conditions = new ArrayList<>();
        if (channel != null) {
            conditions.add(Queries.equal("spec.channel", channel.name()));
        }
        if (status != null) {
            conditions.add(Queries.equal("spec.status", status.name()));
        }

        ListOptions options = buildListOptions(conditions);
        Sort sort = Sort.by(Sort.Order.desc("spec.startedAt"));
        return client.listBy(BackupUploadLog.class, options,
            PageRequestImpl.of(safePage, safeSize, sort));
    }

    /**
     * 查询所有仍处于 PENDING 或 UPLOADING 状态的活跃上传日志。
     */
    public Mono<List<BackupUploadLog>> findActiveLogs() {
        Condition activeCondition = Queries.in("spec.status",
            List.of(UploadStatus.PENDING.name(), UploadStatus.UPLOADING.name()));
        ListOptions options = ListOptions.builder().fieldQuery(activeCondition).build();
        return client.listAll(BackupUploadLog.class, options, Sort.unsorted())
            .collectList();
    }

    /**
     * 查询仍在等待或上传中的备份名称集合，供本地清理流程做白名单保护。
     * FAILED 状态不在此列，避免单次上传失败永久卡住本地磁盘回收。
     */
    public Mono<Set<String>> findActiveBackupNames() {
        return findActiveLogs()
            .map(logs -> logs.stream()
                .map(item -> item.getSpec() != null ? item.getSpec().getBackupName() : null)
                .filter(name -> name != null && !name.isBlank())
                .collect(java.util.stream.Collectors.toSet()));
    }

    /**
     * 查询指定备份尚处于 PENDING（等待打包）状态的预创建上传日志。
     */
    public Mono<List<BackupUploadLog>> findPendingLogsByBackupName(String backupName) {
        if (backupName == null || backupName.isBlank()) {
            return Mono.just(List.of());
        }
        Condition condition = Queries.and(
            Queries.equal("spec.backupName", backupName),
            Queries.equal("spec.status", UploadStatus.PENDING.name())
        );
        ListOptions options = ListOptions.builder().fieldQuery(condition).build();
        return client.listAll(BackupUploadLog.class, options, Sort.unsorted())
            .collectList();
    }

    /**
     * 检查同一备份在指定存储渠道下是否已有 PENDING 或 UPLOADING 状态的上传任务，用于防重复并发提交。
     */
    public Mono<Boolean> hasActiveUpload(String backupName, StorageChannelType channel) {
        if (backupName == null || backupName.isBlank() || channel == null) {
            return Mono.just(false);
        }
        Condition condition = Queries.and(
            Queries.equal("spec.channel", channel.name()),
            Queries.in("spec.status",
                List.of(UploadStatus.PENDING.name(), UploadStatus.UPLOADING.name()))
        );
        ListOptions options = ListOptions.builder().fieldQuery(condition).build();
        return client.listAll(BackupUploadLog.class, options, Sort.unsorted())
            .any(item -> item.getSpec() != null && backupName.equals(item.getSpec().getBackupName()));
    }

    /**
     * 按执行时间倒序保留最新 maxCount 条上传日志，超出部分自动删除，防止 Extension 表无限膨胀。
     */
    public Mono<Integer> trimLogsIfNeeded(int maxCount) {
        int limit = maxCount > 0 ? maxCount : DEFAULT_MAX_LOG_COUNT;
        ListOptions options = ListOptions.builder().fieldQuery(Queries.empty()).build();
        Sort sort = Sort.by(Sort.Order.desc("spec.startedAt"));
        return client.listAll(BackupUploadLog.class, options, sort)
            .skip(limit)
            .filter(oldLog -> oldLog.getSpec() == null
                || (oldLog.getSpec().getStatus() != UploadStatus.PENDING
                    && oldLog.getSpec().getStatus() != UploadStatus.UPLOADING))
            .flatMap(oldLog -> client.delete(oldLog)
                .thenReturn(1)
                .onErrorResume(err -> {
                    log.warn("Failed to trim old upload log {}: {}",
                        oldLog.getMetadata().getName(), err.getMessage());
                    return Mono.just(0);
                }))
            .reduce(0, Integer::sum);
    }

    private ListOptions buildListOptions(List<Condition> conditions) {
        if (conditions.isEmpty()) {
            return ListOptions.builder().fieldQuery(Queries.empty()).build();
        }
        if (conditions.size() == 1) {
            return ListOptions.builder().fieldQuery(conditions.get(0)).build();
        }
        Condition combined = Queries.and(conditions.get(0),
            conditions.subList(1, conditions.size()).toArray(new Condition[0]));
        return ListOptions.builder().fieldQuery(combined).build();
    }
}

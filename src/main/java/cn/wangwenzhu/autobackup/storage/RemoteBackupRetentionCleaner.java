package cn.wangwenzhu.autobackup.storage;

import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.regex.Pattern;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * 远端旧备份保留策略计算与安全清理器。
 * 通过 SAFE_BACKUP_FILE_PATTERN 白名单严格限定只删除本插件命名的 zip 包，并显式排除刚上传的文件，防止误删网盘其他数据。
 */
@Slf4j
@Component
public class RemoteBackupRetentionCleaner {

    public static final Pattern SAFE_BACKUP_FILE_PATTERN =
        Pattern.compile("^(halo-backup-|halo-autobackup-).*\\.zip$");

    /**
     * 按渠道配置的保留策略（按份数 / 按天数）清理远端旧备份；清理失败不会影响主上传成功结果。
     */
    public Mono<Integer> cleanup(BackupStorageProvider provider, String justUploadedFilename) {
        return provider.getRetentionPolicy()
            .defaultIfEmpty(RetentionPolicy.none())
            .flatMap(policy -> {
                if (policy.mode() == null || policy.mode() == RetentionPolicy.RetentionMode.NONE) {
                    return Mono.just(0);
                }
                return provider.listFiles()
                    .flatMap(files -> {
                        List<RemoteBackupFile> matchedBackups = files.stream()
                            .filter(f -> f != null && f.name() != null
                                && SAFE_BACKUP_FILE_PATTERN.matcher(f.name()).matches())
                            .sorted(Comparator.comparing(
                                (RemoteBackupFile f) -> f.modifiedAt() != null
                                    ? f.modifiedAt() : Instant.EPOCH).reversed())
                            .toList();

                        var toDelete = switch (policy.mode()) {
                            case COUNT -> matchedBackups.stream()
                                .skip(Math.max(1, policy.maxCount()))
                                .filter(f -> !f.name().equals(justUploadedFilename))
                                .toList();
                            case DAYS -> {
                                var cutoff = Instant.now()
                                    .minus(Duration.ofDays(Math.max(1, policy.maxDays())));
                                yield matchedBackups.stream()
                                    .filter(f -> !f.name().equals(justUploadedFilename))
                                    .filter(f -> f.modifiedAt() != null
                                        && f.modifiedAt().isBefore(cutoff))
                                    .toList();
                            }
                            case NONE -> List.<RemoteBackupFile>of();
                        };

                        if (toDelete.isEmpty()) {
                            return Mono.just(0);
                        }

                        return Flux.fromIterable(toDelete)
                            .concatMap(file -> provider.deleteFile(file.path())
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
}

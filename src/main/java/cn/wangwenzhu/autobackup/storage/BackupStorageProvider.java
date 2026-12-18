package cn.wangwenzhu.autobackup.storage;

import java.nio.file.Path;
import java.util.List;
import java.util.function.Consumer;
import reactor.core.publisher.Mono;

/**
 * Storage provider SPI for remote backup destinations.
 * Implementations must stay focused on cloud-vendor protocol operations only;
 * retry, log persistence, and remote retention cleanup are handled by BackupUploadOrchestrator.
 */
public interface BackupStorageProvider {

    /**
     * Unique channel identifier for this storage provider.
     */
    StorageChannelType channelType();

    /**
     * Returns whether this storage channel is currently enabled in user settings.
     */
    Mono<Boolean> isEnabled();

    /**
     * Returns the configured remote retention policy for this channel.
     */
    Mono<RetentionPolicy> getRetentionPolicy();

    /**
     * Maximum single-file size in bytes supported by this provider (default 4 GiB).
     */
    default long maxFileSizeBytes() {
        return 4L * 1024 * 1024 * 1024;
    }

    /**
     * Tests connectivity, credentials, and target directory access.
     */
    Mono<ConnectionTestResult> testConnection();

    /**
     * Streams a local backup archive to the configured remote directory.
     * Implementations must not load the entire file into JVM heap memory.
     */
    Mono<StorageUploadResult> uploadFile(Path localFile, String remoteFilename);

    /**
     * 带分片进度回调的上传重载，默认委托给无回调版本以保持多云 SPI 向后兼容。
     */
    default Mono<StorageUploadResult> uploadFile(Path localFile, String remoteFilename,
        Consumer<UploadProgress> progressListener) {
        return uploadFile(localFile, remoteFilename);
    }

    /**
     * Lists files currently stored in the configured remote backup directory.
     */
    Mono<List<RemoteBackupFile>> listBackupFiles();

    /**
     * Deletes a single remote file by its full remote path.
     */
    Mono<Void> deleteRemoteFile(String remotePath);

    /**
     * Refreshes access credentials when the orchestrator catches a token-expired error.
     */
    default Mono<Void> refreshCredentials() {
        return Mono.empty();
    }
}

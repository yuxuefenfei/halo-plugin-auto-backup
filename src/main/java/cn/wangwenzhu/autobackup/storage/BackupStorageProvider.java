package cn.wangwenzhu.autobackup.storage;

import java.util.List;
import reactor.core.publisher.Mono;

/**
 * 多云备份存储提供者 SPI。
 * 实现类仅聚焦具体云厂商的协议交互；重试、日志落库、进度广播与远端安全清理统一由 BackupUploadOrchestrator 编排。
 */
public interface BackupStorageProvider {

    /**
     * 当前存储渠道的唯一标识。
     */
    StorageChannelType channelType();

    /**
     * 当前存储渠道是否已在配置中启用。
     */
    Mono<Boolean> isEnabled();

    /**
     * 获取当前渠道配置的远端保留策略。
     */
    Mono<RetentionPolicy> getRetentionPolicy();

    /**
     * 单文件体积上限（默认 4 GiB）。
     */
    default long maxFileSizeBytes() {
        return 4L * 1024 * 1024 * 1024;
    }

    /**
     * 测试连通性、凭据有效性及目标目录权限。
     */
    Mono<ConnectionTestResult> testConnection();

    /**
     * 流式上传本地备份归档至远端目录，实现类不得将整包读入 JVM 堆内存。
     */
    Mono<StorageUploadResult> upload(UploadRequest request);

    /**
     * 列举远端目标目录下的备份文件。
     */
    Mono<List<RemoteBackupFile>> listFiles();

    /**
     * 按完整远端路径删除单个远端备份文件。
     */
    Mono<Void> deleteFile(String remotePath);

    /**
     * 当编排器捕获凭据过期异常时刷新访问凭据（无 OAuth 场景使用默认空实现）。
     */
    default Mono<Void> refreshCredentials() {
        return Mono.empty();
    }
}

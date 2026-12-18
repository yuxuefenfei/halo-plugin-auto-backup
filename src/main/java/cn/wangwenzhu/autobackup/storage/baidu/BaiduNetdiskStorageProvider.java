package cn.wangwenzhu.autobackup.storage.baidu;

import cn.wangwenzhu.autobackup.storage.BackupStorageProvider;
import cn.wangwenzhu.autobackup.storage.ConnectionTestResult;
import cn.wangwenzhu.autobackup.storage.RemoteBackupFile;
import cn.wangwenzhu.autobackup.storage.RetentionPolicy;
import cn.wangwenzhu.autobackup.storage.SecretMasker;
import cn.wangwenzhu.autobackup.storage.StorageChannelType;
import cn.wangwenzhu.autobackup.storage.StorageException;
import cn.wangwenzhu.autobackup.storage.StorageUploadResult;
import cn.wangwenzhu.autobackup.storage.UploadProgress;
import java.util.function.Consumer;
import java.nio.file.Path;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

/**
 * 百度网盘存储策略 SPI 实现，仅负责衔接 OAuth 凭据与网盘客户端，重试、日志落库与保留清理统一交由编排器处理。
 */
@Component
@RequiredArgsConstructor
public class BaiduNetdiskStorageProvider implements BackupStorageProvider {

    private final BaiduNetdiskClient netdiskClient;
    private final BaiduOAuthService oauthService;
    private final BaiduNetdiskConfigService configService;


    @Override
    public StorageChannelType channelType() {
        return StorageChannelType.BAIDU_NETDISK;
    }

    @Override
    public Mono<Boolean> isEnabled() {
        return fetchConfig().map(BaiduNetdiskConfig::isEnabled);
    }

    @Override
    public Mono<RetentionPolicy> getRetentionPolicy() {
        return fetchConfig().map(BaiduNetdiskConfig::toRetentionPolicy);
    }

    @Override
    public Mono<ConnectionTestResult> testConnection() {
        return fetchConfig()
            .flatMap(config -> {
                String remoteDir;
                try {
                    remoteDir = config.buildRemoteBaseDir();
                } catch (IllegalArgumentException e) {
                    return Mono.just(new ConnectionTestResult(
                        false, e.getMessage(), "", ""));
                }
                return oauthService.getValidAccessToken()
                    .flatMap(token -> executeWithSingleTokenRefresh(
                        token,
                        t -> netdiskClient.getUserInfo(t)
                            .flatMap(userInfo -> netdiskClient.listFiles(t, remoteDir)
                                .map(files -> {
                                    String account = !userInfo.netdiskName().isBlank()
                                        ? userInfo.netdiskName() : userInfo.baiduName();
                                    return new ConnectionTestResult(
                                        true,
                                        String.format("连接成功，当前目标目录已有 %d 个文件",
                                            files.size()),
                                        remoteDir,
                                        account
                                    );
                                }))
                    ));
            })
            .onErrorResume(err -> Mono.just(new ConnectionTestResult(
                false,
                SecretMasker.sanitize(err.getMessage()),
                "",
                ""
            )));
    }

    @Override
    public Mono<StorageUploadResult> uploadFile(Path localFile, String remoteFilename) {
        return uploadFile(localFile, remoteFilename, null);
    }

    @Override
    public Mono<StorageUploadResult> uploadFile(Path localFile, String remoteFilename,
        Consumer<UploadProgress> progressListener) {
        return fetchConfig()
            .flatMap(config -> {
                String remotePath;
                try {
                    remotePath = config.buildRemoteFilePath(remoteFilename);
                } catch (IllegalArgumentException e) {
                    return Mono.error(StorageException.nonRetryable(
                        "BAIDU_INVALID_CONFIG", e.getMessage()));
                }
                return oauthService.getValidAccessToken()
                    .flatMap(token -> netdiskClient.uploadFileChunked(
                        token, localFile, remotePath, progressListener));
            });
    }

    @Override
    public Mono<List<RemoteBackupFile>> listBackupFiles() {
        return fetchConfig()
            .flatMap(config -> {
                String remoteDir;
                try {
                    remoteDir = config.buildRemoteBaseDir();
                } catch (IllegalArgumentException e) {
                    return Mono.error(StorageException.nonRetryable(
                        "BAIDU_INVALID_CONFIG", e.getMessage()));
                }
                return oauthService.getValidAccessToken()
                    .flatMap(token -> executeWithSingleTokenRefresh(
                        token, t -> netdiskClient.listFiles(t, remoteDir)));
            });
    }

    @Override
    public Mono<Void> deleteRemoteFile(String remotePath) {
        return oauthService.getValidAccessToken()
            .flatMap(token -> executeWithSingleTokenRefresh(
                token, t -> netdiskClient.deleteFile(t, remotePath)));
    }

    @Override
    public Mono<Void> refreshCredentials() {
        return oauthService.refreshAccessTokenLocked().then();
    }

    private <T> Mono<T> executeWithSingleTokenRefresh(String initialToken,
        java.util.function.Function<String, Mono<T>> action) {
        return action.apply(initialToken)
            .onErrorResume(err -> {
                if (err instanceof StorageException se && se.isTokenExpired()) {
                    return oauthService.refreshAccessTokenLocked()
                        .flatMap(state -> action.apply(state.accessToken()));
                }
                return Mono.error(err);
            });
    }

    private Mono<BaiduNetdiskConfig> fetchConfig() {
        return configService.getConfig();
    }
}

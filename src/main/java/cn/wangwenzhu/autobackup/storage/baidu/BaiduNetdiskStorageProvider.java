package cn.wangwenzhu.autobackup.storage.baidu;

import cn.wangwenzhu.autobackup.storage.BackupStorageProvider;
import cn.wangwenzhu.autobackup.storage.ConnectionTestResult;
import cn.wangwenzhu.autobackup.storage.RemoteBackupFile;
import cn.wangwenzhu.autobackup.storage.RetentionPolicy;
import cn.wangwenzhu.autobackup.storage.SecretMasker;
import cn.wangwenzhu.autobackup.storage.StorageChannelType;
import cn.wangwenzhu.autobackup.storage.StorageException;
import cn.wangwenzhu.autobackup.storage.StorageUploadResult;
import java.nio.file.Path;
import java.util.List;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;
import run.halo.app.plugin.ReactiveSettingFetcher;

/**
 * Baidu Netdisk implementation of BackupStorageProvider SPI.
 * Strictly delegates protocol operations to BaiduNetdiskClient and BaiduOAuthService.
 */
@Component
public class BaiduNetdiskStorageProvider implements BackupStorageProvider {

    private final BaiduNetdiskClient netdiskClient;
    private final BaiduOAuthService oauthService;
    private final ReactiveSettingFetcher settingFetcher;

    public BaiduNetdiskStorageProvider(
        BaiduNetdiskClient netdiskClient,
        BaiduOAuthService oauthService,
        ReactiveSettingFetcher settingFetcher) {
        this.netdiskClient = netdiskClient;
        this.oauthService = oauthService;
        this.settingFetcher = settingFetcher;
    }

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
                    .flatMap(token -> netdiskClient.uploadFileChunked(token, localFile, remotePath));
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
                        .flatMap(state -> action.apply(state.getAccessToken()));
                }
                return Mono.error(err);
            });
    }

    private Mono<BaiduNetdiskConfig> fetchConfig() {
        return settingFetcher.fetch(BaiduNetdiskConfig.SETTINGS_GROUP, BaiduNetdiskConfig.class)
            .defaultIfEmpty(new BaiduNetdiskConfig());
    }
}

package cn.wangwenzhu.autobackup;

import cn.wangwenzhu.autobackup.log.BackupUploadLog;
import cn.wangwenzhu.autobackup.log.UploadLogService;
import cn.wangwenzhu.autobackup.log.UploadStatus;
import cn.wangwenzhu.autobackup.storage.BackupUploadOrchestrator;
import cn.wangwenzhu.autobackup.storage.ConnectionTestResult;
import cn.wangwenzhu.autobackup.storage.SecretMasker;
import cn.wangwenzhu.autobackup.storage.StorageChannelType;
import cn.wangwenzhu.autobackup.storage.StorageException;
import cn.wangwenzhu.autobackup.storage.UploadProgress;
import cn.wangwenzhu.autobackup.storage.UploadProgressHub;
import org.springframework.http.MediaType;
import org.springframework.http.codec.ServerSentEvent;
import cn.wangwenzhu.autobackup.storage.baidu.BaiduNetdiskConfigService;
import cn.wangwenzhu.autobackup.storage.baidu.BaiduNetdiskStorageProvider;
import cn.wangwenzhu.autobackup.storage.baidu.BaiduOAuthService;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springdoc.core.fn.builders.apiresponse.Builder;
import org.springdoc.webflux.core.fn.SpringdocRouteBuilder;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import run.halo.app.core.extension.endpoint.CustomEndpoint;
import run.halo.app.extension.GroupVersion;
import run.halo.app.extension.ListResult;
import run.halo.app.migration.Backup;

@Slf4j
@Component
@RequiredArgsConstructor
public class AutoBackupEndpoint implements CustomEndpoint {

    private static final String API_TAG = "AutoBackupV1alpha1Console";

    private final BaseConfigService baseConfigService;
    private final BaiduNetdiskConfigService baiduConfigService;
    private final BaiduOAuthService baiduOAuthService;
    private final BaiduNetdiskStorageProvider baiduStorageProvider;
    private final UploadLogService uploadLogService;
    private final BackupUploadOrchestrator orchestrator;
    private final UploadProgressHub progressHub;
    private final AutoBackupTask autoBackupTask;


    public record AuthCodeRequest(String code) {
    }

    public record UploadLogItemVo(
        String name,
        String batchId,
        String backupName,
        String backupFilename,
        Long fileSize,
        StorageChannelType channel,
        String channelDisplayName,
        String remotePath,
        UploadStatus status,
        Integer retryCount,
        Instant startedAt,
        Instant finishedAt,
        Long durationMs,
        String errorCode,
        String errorMessage,
        Integer cleanedRemoteCount,
        boolean localFileExists,
        UploadProgress progress
    ) {
    }

    @Override
    public RouterFunction<ServerResponse> endpoint() {
        return SpringdocRouteBuilder.route()
            .GET("/config-interval", this::interval,
                builder -> builder.operationId("intervalMapping")
                    .description("Get backup interval options")
                    .tag(API_TAG)
                    .response(Builder.responseBuilder()
                        .implementation(ListResult.generateGenericClass(IntervalVo.class))))
            .GET("/base-config", this::getBaseConfig,
                builder -> builder.operationId("getBaseAutoBackupConfig")
                    .description("Get base auto-backup settings")
                    .tag(API_TAG)
                    .response(Builder.responseBuilder().implementation(AutoBackupConfig.class)))
            .PUT("/base-config", this::updateBaseConfig,
                builder -> builder.operationId("updateBaseAutoBackupConfig")
                    .description("Update base auto-backup settings and reschedule task")
                    .tag(API_TAG)
                    .response(Builder.responseBuilder().implementation(AutoBackupConfig.class)))
            .GET("/baidu-netdisk/config", this::getBaiduConfig,
                builder -> builder.operationId("getBaiduNetdiskConfig")
                    .description("Get masked Baidu Netdisk configuration")
                    .tag(API_TAG)
                    .response(Builder.responseBuilder()
                        .implementation(BaiduNetdiskConfigService.MaskedBaiduConfig.class)))
            .PUT("/baidu-netdisk/config", this::updateBaiduConfig,
                builder -> builder.operationId("updateBaiduNetdiskConfig")
                    .description("Update Baidu Netdisk configuration")
                    .tag(API_TAG)
                    .response(Builder.responseBuilder()
                        .implementation(BaiduNetdiskConfigService.MaskedBaiduConfig.class)))
            .GET("/baidu-netdisk/auth-url", this::getBaiduAuthUrl,
                builder -> builder.operationId("getBaiduNetdiskAuthUrl")
                    .description("Generate Baidu Netdisk OAuth oob authorization URL")
                    .tag(API_TAG)
                    .response(Builder.responseBuilder().implementation(Map.class)))
            .POST("/baidu-netdisk/auth-code", this::exchangeBaiduAuthCode,
                builder -> builder.operationId("exchangeBaiduNetdiskAuthCode")
                    .description("Exchange Baidu Netdisk OAuth authorization code for token")
                    .tag(API_TAG)
                    .response(Builder.responseBuilder()
                        .implementation(BaiduOAuthService.AuthStatus.class)))
            .GET("/baidu-netdisk/auth-status", this::getBaiduAuthStatus,
                builder -> builder.operationId("getBaiduNetdiskAuthStatus")
                    .description("Get masked Baidu Netdisk authorization status")
                    .tag(API_TAG)
                    .response(Builder.responseBuilder()
                        .implementation(BaiduOAuthService.AuthStatus.class)))
            .POST("/baidu-netdisk/test-connection", this::testBaiduConnection,
                builder -> builder.operationId("testBaiduNetdiskConnection")
                    .description("Test Baidu Netdisk connectivity and remote directory access")
                    .tag(API_TAG)
                    .response(Builder.responseBuilder()
                        .implementation(ConnectionTestResult.class)))
            .GET("/upload-logs", this::listUploadLogs,
                builder -> builder.operationId("listBackupUploadLogs")
                    .description("List cloud backup upload logs with pagination and filters")
                    .tag(API_TAG)
                    .response(Builder.responseBuilder()
                        .implementation(ListResult.generateGenericClass(UploadLogItemVo.class))))
            .GET("/upload-logs/events", this::streamUploadEvents,
                builder -> builder.operationId("streamBackupUploadEvents")
                    .description("Stream real-time upload status and slice progress events via SSE")
                    .tag(API_TAG))
            .POST("/upload-logs/{name}/retry", this::retryUploadLog,
                builder -> builder.operationId("retryBackupUploadLog")
                    .description("Retry a failed backup upload log record")
                    .tag(API_TAG)
                    .response(Builder.responseBuilder().implementation(UploadLogItemVo.class)))
            .POST("/backup-and-upload", this::triggerBackupAndUpload,
                builder -> builder.operationId("triggerBackupAndUpload")
                    .description("Trigger a full backup and cloud upload immediately")
                    .tag(API_TAG)
                    .response(Builder.responseBuilder().implementation(Map.class)))
            .build();
    }

    private Mono<ServerResponse> interval(ServerRequest request) {
        var list = IntStream.rangeClosed(1, 30)
            .mapToObj(value -> new IntervalVo(String.valueOf(value), value))
            .toList();
        return ServerResponse.ok()
            .bodyValue(new ListResult<>(1, list.size(), list.size(), list));
    }

    private Mono<ServerResponse> getBaseConfig(ServerRequest request) {
        return baseConfigService.getConfig()
            .flatMap(cfg -> ServerResponse.ok().bodyValue(cfg))
            .onErrorResume(this::handleError);
    }

    private Mono<ServerResponse> updateBaseConfig(ServerRequest request) {
        return request.bodyToMono(AutoBackupConfig.class)
            .flatMap(baseConfigService::updateConfig)
            .doOnNext(updated -> {
                log.info("Base auto-backup config updated, rescheduling task");
                autoBackupTask.rescheduleTask(false);
            })
            .flatMap(cfg -> ServerResponse.ok().bodyValue(cfg))
            .onErrorResume(this::handleError);
    }

    private Mono<ServerResponse> getBaiduConfig(ServerRequest request) {
        return baiduConfigService.getMaskedConfig()
            .flatMap(cfg -> ServerResponse.ok().bodyValue(cfg))
            .onErrorResume(this::handleError);
    }

    private Mono<ServerResponse> updateBaiduConfig(ServerRequest request) {
        return request.bodyToMono(BaiduNetdiskConfigService.UpdateBaiduConfigRequest.class)
            .flatMap(baiduConfigService::updateConfig)
            .flatMap(cfg -> ServerResponse.ok().bodyValue(cfg))
            .onErrorResume(this::handleError);
    }

    private Mono<ServerResponse> getBaiduAuthUrl(ServerRequest request) {
        String appKeyOverride = request.queryParam("appKey").orElse(null);
        return baiduOAuthService.buildAuthorizeUrl(appKeyOverride)
            .flatMap(url -> ServerResponse.ok().bodyValue(Map.of("authorizeUrl", url)))
            .onErrorResume(this::handleError);
    }

    private Mono<ServerResponse> exchangeBaiduAuthCode(ServerRequest request) {
        return request.bodyToMono(AuthCodeRequest.class)
            .flatMap(body -> baiduOAuthService.exchangeAuthorizationCode(
                body != null ? body.code() : null))
            .flatMap(status -> ServerResponse.ok().bodyValue(status))
            .onErrorResume(this::handleError);
    }

    private Mono<ServerResponse> getBaiduAuthStatus(ServerRequest request) {
        return baiduOAuthService.getAuthStatus()
            .flatMap(status -> ServerResponse.ok().bodyValue(status))
            .onErrorResume(this::handleError);
    }

    private Mono<ServerResponse> testBaiduConnection(ServerRequest request) {
        return baiduStorageProvider.testConnection()
            .flatMap(result -> ServerResponse.ok().bodyValue(result))
            .onErrorResume(this::handleError);
    }

    private Mono<ServerResponse> streamUploadEvents(ServerRequest request) {
        return ServerResponse.ok()
            .contentType(MediaType.TEXT_EVENT_STREAM)
            .header("Cache-Control", "no-cache")
            .header("X-Accel-Buffering", "no")
            .body(progressHub.subscribe(), ServerSentEvent.class);
    }

    private Mono<ServerResponse> listUploadLogs(ServerRequest request) {
        int page = parseIntParam(request, "page", 1);
        int size = parseIntParam(request, "size", 20);
        StorageChannelType channel = parseEnumParam(request, "channel", StorageChannelType.class);
        UploadStatus status = parseEnumParam(request, "status", UploadStatus.class);

        return uploadLogService.listLogs(channel, status, page, size)
            .flatMap(result -> Mono.fromCallable(() -> {
                List<UploadLogItemVo> items = result.getItems().stream()
                    .map(this::toLogVo)
                    .toList();
                return new ListResult<>(result.getPage(), result.getSize(),
                    result.getTotal(), items);
            }).subscribeOn(Schedulers.boundedElastic()))
            .flatMap(voResult -> ServerResponse.ok().bodyValue(voResult))
            .onErrorResume(this::handleError);
    }

    private Mono<ServerResponse> retryUploadLog(ServerRequest request) {
        String logName = request.pathVariable("name");
        return orchestrator.retryUploadAsync(logName)
            .flatMap(logRecord -> Mono.fromCallable(() -> toLogVo(logRecord))
                .subscribeOn(Schedulers.boundedElastic()))
            .flatMap(vo -> ServerResponse.accepted().bodyValue(vo))
            .onErrorResume(this::handleError);
    }

    private Mono<ServerResponse> triggerBackupAndUpload(ServerRequest request) {
        return Mono.fromCallable(autoBackupTask::triggerBackupNow)
            .subscribeOn(Schedulers.boundedElastic())
            .flatMap((Backup backup) -> ServerResponse.ok().bodyValue(Map.of(
                "backupName", backup.getMetadata().getName(),
                "message", "已触发备份任务，打包完成后将自动执行云端上传"
            )))
            .onErrorResume(this::handleError);
    }

    private UploadLogItemVo toLogVo(BackupUploadLog record) {
        BackupUploadLog.Spec spec = record.getSpec() != null
            ? record.getSpec() : new BackupUploadLog.Spec();
        String name = record.getMetadata() != null ? record.getMetadata().getName() : "";
        boolean localExists = orchestrator.isLocalBackupFileExists(spec.getBackupFilename());
        return new UploadLogItemVo(
            name,
            spec.getBatchId(),
            spec.getBackupName(),
            spec.getBackupFilename(),
            spec.getFileSize(),
            spec.getChannel(),
            spec.getChannel() != null ? spec.getChannel().getDisplayName() : "",
            spec.getRemotePath(),
            spec.getStatus(),
            spec.getRetryCount(),
            spec.getStartedAt(),
            spec.getFinishedAt(),
            spec.getDurationMs(),
            spec.getErrorCode(),
            SecretMasker.sanitize(spec.getErrorMessage()),
            spec.getCleanedRemoteCount(),
            localExists,
            (spec.getStatus() == UploadStatus.UPLOADING || spec.getStatus() == UploadStatus.PENDING)
                ? progressHub.getProgress(name) : null
        );
    }

    private Mono<ServerResponse> handleError(Throwable err) {
        var code = switch (err) {
            case StorageException se when se.getErrorCode() != null -> se.getErrorCode();
            default -> "INTERNAL_ERROR";
        };
        var message = SecretMasker.sanitize(
            err.getMessage() != null ? err.getMessage() : "请求处理失败");
        var status = switch (err) {
            case StorageException se when "UPLOAD_ALREADY_IN_PROGRESS".equals(se.getErrorCode()) ->
                HttpStatus.CONFLICT;
            case StorageException ignored -> HttpStatus.BAD_REQUEST;
            default -> HttpStatus.INTERNAL_SERVER_ERROR;
        };
        log.warn("Admin API error code={} status={} message={}", code, status.value(), message);
        return ServerResponse.status(status)
            .bodyValue(Map.of(
                "errorCode", code,
                "message", message
            ));
    }

    private int parseIntParam(ServerRequest request, String name, int defaultVal) {
        return request.queryParam(name)
            .map(v -> {
                try {
                    return Integer.parseInt(v);
                } catch (NumberFormatException ignored) {
                    return defaultVal;
                }
            })
            .orElse(defaultVal);
    }

    private <E extends Enum<E>> E parseEnumParam(ServerRequest request, String name,
        Class<E> enumType) {
        return request.queryParam(name)
            .filter(v -> !v.isBlank())
            .map(v -> {
                try {
                    return Enum.valueOf(enumType, v.trim().toUpperCase());
                } catch (IllegalArgumentException ignored) {
                    return null;
                }
            })
            .orElse(null);
    }

    @Override
    public GroupVersion groupVersion() {
        return new GroupVersion("autobackup.wangwenzhu.cn", "v1alpha1");
    }
}

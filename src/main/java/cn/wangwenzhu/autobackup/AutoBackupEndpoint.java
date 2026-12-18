package cn.wangwenzhu.autobackup;

import cn.wangwenzhu.autobackup.log.BackupUploadLog;
import cn.wangwenzhu.autobackup.log.UploadLogService;
import cn.wangwenzhu.autobackup.log.UploadStatus;
import cn.wangwenzhu.autobackup.storage.BackupUploadOrchestrator;
import cn.wangwenzhu.autobackup.storage.SecretMasker;
import cn.wangwenzhu.autobackup.storage.StorageChannelType;
import cn.wangwenzhu.autobackup.storage.UploadProgress;
import cn.wangwenzhu.autobackup.storage.UploadProgressHub;
import java.nio.file.Files;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springdoc.core.fn.builders.apiresponse.Builder;
import org.springdoc.webflux.core.fn.SpringdocRouteBuilder;
import org.springframework.http.MediaType;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import run.halo.app.core.extension.endpoint.CustomEndpoint;
import run.halo.app.extension.GroupVersion;
import run.halo.app.extension.ListResult;
import run.halo.app.infra.BackupRootGetter;
import run.halo.app.migration.Backup;

@Slf4j
@Component
@RequiredArgsConstructor
public class AutoBackupEndpoint implements CustomEndpoint {

    private static final Duration SSE_HEARTBEAT_INTERVAL = Duration.ofSeconds(15);

    private final BaseConfigService baseConfigService;
    private final UploadLogService uploadLogService;
    private final BackupUploadOrchestrator orchestrator;
    private final UploadProgressHub progressHub;
    private final BackupRootGetter backupRootGetter;
    private final AutoBackupTask autoBackupTask;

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
                    .tag(EndpointSupport.API_TAG)
                    .response(Builder.responseBuilder()
                        .implementation(ListResult.generateGenericClass(IntervalVo.class))))
            .GET("/base-config", this::getBaseConfig,
                builder -> builder.operationId("getBaseAutoBackupConfig")
                    .description("Get base auto-backup settings")
                    .tag(EndpointSupport.API_TAG)
                    .response(Builder.responseBuilder().implementation(AutoBackupConfig.class)))
            .PUT("/base-config", this::updateBaseConfig,
                builder -> builder.operationId("updateBaseAutoBackupConfig")
                    .description("Update base auto-backup settings and reschedule task")
                    .tag(EndpointSupport.API_TAG)
                    .response(Builder.responseBuilder().implementation(AutoBackupConfig.class)))
            .GET("/upload-logs", this::listUploadLogs,
                builder -> builder.operationId("listBackupUploadLogs")
                    .description("List cloud backup upload logs with pagination and filters")
                    .tag(EndpointSupport.API_TAG)
                    .response(Builder.responseBuilder()
                        .implementation(ListResult.generateGenericClass(UploadLogItemVo.class))))
            .GET("/upload-logs/events", this::streamUploadEvents,
                builder -> builder.operationId("streamBackupUploadEvents")
                    .description("Stream real-time upload status and slice progress events via SSE")
                    .tag(EndpointSupport.API_TAG))
            .POST("/upload-logs/{name}/retry", this::retryUploadLog,
                builder -> builder.operationId("retryBackupUploadLog")
                    .description("Retry a failed backup upload log record")
                    .tag(EndpointSupport.API_TAG)
                    .response(Builder.responseBuilder().implementation(UploadLogItemVo.class)))
            .POST("/backup-and-upload", this::triggerBackupAndUpload,
                builder -> builder.operationId("triggerBackupAndUpload")
                    .description("Trigger a full backup and cloud upload immediately")
                    .tag(EndpointSupport.API_TAG)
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
            .onErrorResume(EndpointSupport::handleError);
    }

    private Mono<ServerResponse> updateBaseConfig(ServerRequest request) {
        return request.bodyToMono(AutoBackupConfig.class)
            .flatMap(baseConfigService::updateConfig)
            .doOnNext(updated -> {
                log.info("Base auto-backup config updated, rescheduling task");
                autoBackupTask.rescheduleTask(false);
            })
            .flatMap(cfg -> ServerResponse.ok().bodyValue(cfg))
            .onErrorResume(EndpointSupport::handleError);
    }

    private Mono<ServerResponse> streamUploadEvents(ServerRequest request) {
        ServerSentEvent<UploadProgressHub.UploadEvent> connected =
            ServerSentEvent.<UploadProgressHub.UploadEvent>builder()
                .comment("connected")
                .build();
        Flux<ServerSentEvent<UploadProgressHub.UploadEvent>> heartbeats =
            Flux.interval(SSE_HEARTBEAT_INTERVAL)
                .map(tick -> ServerSentEvent.<UploadProgressHub.UploadEvent>builder()
                    .comment("keepalive")
                    .build());
        Flux<ServerSentEvent<UploadProgressHub.UploadEvent>> events = progressHub.subscribe()
            .map(event -> ServerSentEvent.<UploadProgressHub.UploadEvent>builder(event)
                .event("upload-event")
                .build());
        Flux<ServerSentEvent<UploadProgressHub.UploadEvent>> stream =
            Flux.concat(Flux.just(connected), Flux.merge(events, heartbeats));

        return ServerResponse.ok()
            .contentType(MediaType.TEXT_EVENT_STREAM)
            .header("Cache-Control", "no-cache")
            .header("X-Accel-Buffering", "no")
            .body(stream, ServerSentEvent.class);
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
            .onErrorResume(EndpointSupport::handleError);
    }

    private Mono<ServerResponse> retryUploadLog(ServerRequest request) {
        String logName = request.pathVariable("name");
        return orchestrator.retryUpload(logName)
            .flatMap(logRecord -> Mono.fromCallable(() -> toLogVo(logRecord))
                .subscribeOn(Schedulers.boundedElastic()))
            .flatMap(vo -> ServerResponse.accepted().bodyValue(vo))
            .onErrorResume(EndpointSupport::handleError);
    }

    private Mono<ServerResponse> triggerBackupAndUpload(ServerRequest request) {
        return Mono.fromCallable(autoBackupTask::triggerBackupNow)
            .subscribeOn(Schedulers.boundedElastic())
            .flatMap((Backup backup) -> ServerResponse.ok().bodyValue(Map.of(
                "backupName", backup.getMetadata().getName(),
                "message", "已触发备份任务，打包完成后将自动执行云端上传"
            )))
            .onErrorResume(EndpointSupport::handleError);
    }

    private UploadLogItemVo toLogVo(BackupUploadLog record) {
        BackupUploadLog.Spec spec = record.getSpec() != null
            ? record.getSpec() : new BackupUploadLog.Spec();
        String name = record.getMetadata() != null ? record.getMetadata().getName() : "";
        boolean localExists = spec.getStatus() == UploadStatus.FAILED
            && isLocalBackupFileExists(spec.getBackupFilename());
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

    private boolean isLocalBackupFileExists(String filename) {
        if (filename == null || filename.isBlank()) {
            return false;
        }
        return Files.isRegularFile(backupRootGetter.get().resolve(filename));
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
        return EndpointSupport.GROUP_VERSION;
    }
}

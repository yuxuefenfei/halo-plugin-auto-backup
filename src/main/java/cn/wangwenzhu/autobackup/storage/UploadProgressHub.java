package cn.wangwenzhu.autobackup.storage;

import cn.wangwenzhu.autobackup.log.UploadStatus;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.ConcurrentHashMap;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;

/**
 * 上传进度与状态事件广播中心（纯内存）。
 * 为 SSE 订阅方推送实时分片进度与终态变更，同时向列表接口提供进行中任务的最新进度快照。
 */
@Slf4j
@Component
public class UploadProgressHub {

    public static final String EVENT_CREATED = "CREATED";
    public static final String EVENT_PROGRESS = "PROGRESS";
    public static final String EVENT_COMPLETED = "COMPLETED";

    private static final Duration HEARTBEAT_INTERVAL = Duration.ofSeconds(15);

    private final ConcurrentHashMap<String, UploadProgress> activeProgress = new ConcurrentHashMap<>();
    private final Sinks.Many<UploadEvent> sink = Sinks.many().multicast().directBestEffort();

    public record UploadEvent(
        String type,
        String logName,
        UploadStatus status,
        UploadProgress progress,
        Instant timestamp
    ) {
    }

    public void publishCreated(String logName, UploadStatus status) {
        if (logName == null || logName.isBlank()) {
            return;
        }
        emit(new UploadEvent(EVENT_CREATED, logName, status, activeProgress.get(logName),
            Instant.now()));
    }

    public void publishProgress(String logName, UploadProgress progress) {
        if (logName == null || logName.isBlank() || progress == null) {
            return;
        }
        activeProgress.put(logName, progress);
        emit(new UploadEvent(EVENT_PROGRESS, logName, UploadStatus.UPLOADING, progress,
            Instant.now()));
    }

    public void publishCompleted(String logName, UploadStatus finalStatus) {
        if (logName == null || logName.isBlank()) {
            return;
        }
        activeProgress.remove(logName);
        emit(new UploadEvent(EVENT_COMPLETED, logName, finalStatus, null, Instant.now()));
    }

    public void clear(String logName) {
        if (logName != null) {
            activeProgress.remove(logName);
        }
    }

    public UploadProgress getProgress(String logName) {
        if (logName == null || logName.isBlank()) {
            return null;
        }
        return activeProgress.get(logName);
    }

    /**
     * 订阅上传事件流：连接建立立即输出一条注释帧促发反代刷新响应头，随后每 15 秒发送保活心跳。
     */
    public Flux<ServerSentEvent<UploadEvent>> subscribe() {
        ServerSentEvent<UploadEvent> connected = ServerSentEvent.<UploadEvent>builder()
            .comment("connected")
            .build();
        Flux<ServerSentEvent<UploadEvent>> heartbeats = Flux.interval(HEARTBEAT_INTERVAL)
            .map(tick -> ServerSentEvent.<UploadEvent>builder()
                .comment("keepalive")
                .build());
        Flux<ServerSentEvent<UploadEvent>> events = sink.asFlux()
            .map(event -> ServerSentEvent.<UploadEvent>builder(event)
                .event("upload-event")
                .build());
        return Flux.concat(Flux.just(connected), Flux.merge(events, heartbeats));
    }

    private void emit(UploadEvent event) {
        Sinks.EmitResult result = sink.tryEmitNext(event);
        if (result.isFailure() && result != Sinks.EmitResult.FAIL_ZERO_SUBSCRIBER) {
            log.debug("UploadProgressHub dropped event {} for {}: {}",
                event.type(), event.logName(), result);
        }
    }
}

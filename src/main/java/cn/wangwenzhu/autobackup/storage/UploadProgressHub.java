package cn.wangwenzhu.autobackup.storage;

import cn.wangwenzhu.autobackup.log.UploadStatus;
import jakarta.annotation.PreDestroy;
import java.time.Instant;
import java.util.concurrent.ConcurrentHashMap;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;

/**
 * 上传进度与状态事件广播中心（纯内存领域事件流）。
 * 维护进行中任务的最新进度快照，并向订阅方广播创建、分片进度与终态事件；SSE 帧包装与心跳由端点层负责。
 */
@Slf4j
@Component
public class UploadProgressHub {

    public static final String EVENT_CREATED = "CREATED";
    public static final String EVENT_PROGRESS = "PROGRESS";
    public static final String EVENT_COMPLETED = "COMPLETED";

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

    public UploadProgress getProgress(String logName) {
        if (logName == null || logName.isBlank()) {
            return null;
        }
        return activeProgress.get(logName);
    }

    /**
     * 订阅纯领域上传事件流。
     */
    public Flux<UploadEvent> subscribe() {
        return sink.asFlux();
    }

    @PreDestroy
    public void shutdown() {
        activeProgress.clear();
        sink.tryEmitComplete();
    }

    private void emit(UploadEvent event) {
        Sinks.EmitResult result = sink.tryEmitNext(event);
        if (result.isFailure() && result != Sinks.EmitResult.FAIL_ZERO_SUBSCRIBER) {
            log.debug("UploadProgressHub dropped event {} for {}: {}",
                event.type(), event.logName(), result);
        }
    }
}

package cn.wangwenzhu.autobackup;

import cn.wangwenzhu.autobackup.storage.SecretMasker;
import cn.wangwenzhu.autobackup.storage.StorageException;
import java.util.Map;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Mono;

/**
 * 统一管理端 CustomEndpoint 异常响应映射，确保各渠道端点返回一致的脱敏错误结构。
 */
@Slf4j
public final class EndpointErrorSupport {

    private EndpointErrorSupport() {
    }

    public static Mono<ServerResponse> handleError(Throwable err) {
        var code = switch (err) {
            case StorageException se when se.getErrorCode() != null -> se.getErrorCode();
            case IllegalArgumentException ignored -> "INVALID_REQUEST";
            default -> "INTERNAL_ERROR";
        };
        var message = SecretMasker.sanitize(
            err.getMessage() != null ? err.getMessage() : "请求处理失败");
        var status = switch (err) {
            case StorageException se when "UPLOAD_ALREADY_IN_PROGRESS".equals(se.getErrorCode()) ->
                HttpStatus.CONFLICT;
            case StorageException ignored -> HttpStatus.BAD_REQUEST;
            case IllegalArgumentException ignored -> HttpStatus.BAD_REQUEST;
            default -> HttpStatus.INTERNAL_SERVER_ERROR;
        };
        log.warn("Admin API error code={} status={} message={}", code, status.value(), message);
        return ServerResponse.status(status)
            .bodyValue(Map.of(
                "errorCode", code,
                "message", message
            ));
    }
}

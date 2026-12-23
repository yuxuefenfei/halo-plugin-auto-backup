package cn.wangwenzhu.autobackup;

import cn.wangwenzhu.autobackup.storage.SecretMasker;
import cn.wangwenzhu.autobackup.storage.StorageException;
import java.util.Map;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.web.reactive.function.server.ServerResponse;
import org.springframework.web.server.ServerWebInputException;
import reactor.core.publisher.Mono;
import run.halo.app.extension.GroupVersion;

/**
 * 管理端 CustomEndpoint 共享元数据与异常响应映射，确保各渠道端点共享一致的分组版本、文档标签与脱敏错误结构。
 */
@Slf4j
public final class EndpointSupport {

    public static final String API_TAG = "AutoBackupV1alpha1Console";
    public static final GroupVersion GROUP_VERSION =
        new GroupVersion("autobackup.wangwenzhu.cn", "v1alpha1");

    private EndpointSupport() {
    }

    public static Mono<ServerResponse> handleError(Throwable err) {
        var code = switch (err) {
            case StorageException se when se.getErrorCode() != null -> se.getErrorCode();
            case IllegalArgumentException ignored -> "INVALID_REQUEST";
            case ServerWebInputException ignored -> "INVALID_REQUEST";
            default -> "INTERNAL_ERROR";
        };
        var rawMessage = err instanceof ServerWebInputException
            ? "请求参数格式错误"
            : (err.getMessage() != null ? err.getMessage() : "请求处理失败");
        var message = SecretMasker.sanitize(rawMessage);
        var status = switch (err) {
            case StorageException se when isConflictCode(se.getErrorCode()) ->
                HttpStatus.CONFLICT;
            case StorageException ignored -> HttpStatus.BAD_REQUEST;
            case IllegalArgumentException ignored -> HttpStatus.BAD_REQUEST;
            case ServerWebInputException ignored -> HttpStatus.BAD_REQUEST;
            default -> HttpStatus.INTERNAL_SERVER_ERROR;
        };
        log.warn("Admin API error code={} status={} message={}", code, status.value(), message);
        return ServerResponse.status(status)
            .bodyValue(Map.of(
                "errorCode", code,
                "message", message
            ));
    }

    private static boolean isConflictCode(String errorCode) {
        return "UPLOAD_ALREADY_IN_PROGRESS".equals(errorCode)
            || "BACKUP_ALREADY_IN_PROGRESS".equals(errorCode);
    }
}

package cn.wangwenzhu.autobackup.storage.baidu;

import cn.wangwenzhu.autobackup.storage.ConnectionTestResult;
import cn.wangwenzhu.autobackup.storage.SecretMasker;
import cn.wangwenzhu.autobackup.storage.StorageException;
import java.util.Map;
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
import run.halo.app.core.extension.endpoint.CustomEndpoint;
import run.halo.app.extension.GroupVersion;

/**
 * 百度网盘渠道专属管理端接口，与通用自动备份端点解耦，共享同一 API GroupVersion。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class BaiduNetdiskEndpoint implements CustomEndpoint {

    private static final String API_TAG = "AutoBackupV1alpha1Console";

    private final BaiduNetdiskConfigService baiduConfigService;
    private final BaiduOAuthService baiduOAuthService;
    private final BaiduNetdiskStorageProvider baiduStorageProvider;

    public record AuthCodeRequest(String code) {
    }

    @Override
    public RouterFunction<ServerResponse> endpoint() {
        return SpringdocRouteBuilder.route()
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
            .build();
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

    private Mono<ServerResponse> handleError(Throwable err) {
        var code = switch (err) {
            case StorageException se when se.getErrorCode() != null -> se.getErrorCode();
            default -> "INTERNAL_ERROR";
        };
        var message = SecretMasker.sanitize(
            err.getMessage() != null ? err.getMessage() : "请求处理失败");
        var status = err instanceof StorageException
            ? HttpStatus.BAD_REQUEST : HttpStatus.INTERNAL_SERVER_ERROR;
        log.warn("Baidu Netdisk API error code={} status={} message={}",
            code, status.value(), message);
        return ServerResponse.status(status)
            .bodyValue(Map.of(
                "errorCode", code,
                "message", message
            ));
    }

    @Override
    public GroupVersion groupVersion() {
        return new GroupVersion("autobackup.wangwenzhu.cn", "v1alpha1");
    }
}

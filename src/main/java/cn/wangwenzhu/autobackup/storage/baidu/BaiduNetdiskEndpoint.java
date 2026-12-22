package cn.wangwenzhu.autobackup.storage.baidu;

import cn.wangwenzhu.autobackup.EndpointSupport;
import cn.wangwenzhu.autobackup.storage.ConnectionTestResult;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springdoc.core.fn.builders.apiresponse.Builder;
import org.springdoc.webflux.core.fn.SpringdocRouteBuilder;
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
@Component
@RequiredArgsConstructor
public class BaiduNetdiskEndpoint implements CustomEndpoint {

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
                    .tag(EndpointSupport.API_TAG)
                    .response(Builder.responseBuilder()
                        .implementation(BaiduNetdiskConfigService.MaskedBaiduConfig.class)))
            .PUT("/baidu-netdisk/config", this::updateBaiduConfig,
                builder -> builder.operationId("updateBaiduNetdiskConfig")
                    .description("Update Baidu Netdisk configuration")
                    .tag(EndpointSupport.API_TAG)
                    .response(Builder.responseBuilder()
                        .implementation(BaiduNetdiskConfigService.MaskedBaiduConfig.class)))
            .GET("/baidu-netdisk/auth-url", this::getBaiduAuthUrl,
                builder -> builder.operationId("getBaiduNetdiskAuthUrl")
                    .description("Generate Baidu Netdisk OAuth oob authorization URL")
                    .tag(EndpointSupport.API_TAG)
                    .response(Builder.responseBuilder().implementation(Map.class)))
            .POST("/baidu-netdisk/auth-code", this::exchangeBaiduAuthCode,
                builder -> builder.operationId("exchangeBaiduNetdiskAuthCode")
                    .description("Exchange Baidu Netdisk OAuth authorization code for token")
                    .tag(EndpointSupport.API_TAG)
                    .response(Builder.responseBuilder()
                        .implementation(BaiduOAuthService.AuthStatus.class)))
            .GET("/baidu-netdisk/auth-status", this::getBaiduAuthStatus,
                builder -> builder.operationId("getBaiduNetdiskAuthStatus")
                    .description("Get masked Baidu Netdisk authorization status")
                    .tag(EndpointSupport.API_TAG)
                    .response(Builder.responseBuilder()
                        .implementation(BaiduOAuthService.AuthStatus.class)))
            .POST("/baidu-netdisk/test-connection", this::testBaiduConnection,
                builder -> builder.operationId("testBaiduNetdiskConnection")
                    .description("Test Baidu Netdisk connectivity and remote directory access")
                    .tag(EndpointSupport.API_TAG)
                    .response(Builder.responseBuilder()
                        .implementation(ConnectionTestResult.class)))
            .build();
    }

    private Mono<ServerResponse> getBaiduConfig(ServerRequest request) {
        return baiduConfigService.getMaskedConfig()
            .flatMap(cfg -> ServerResponse.ok().bodyValue(cfg))
            .onErrorResume(EndpointSupport::handleError);
    }

    private Mono<ServerResponse> updateBaiduConfig(ServerRequest request) {
        return request.bodyToMono(BaiduNetdiskConfigService.UpdateBaiduConfigRequest.class)
            .switchIfEmpty(Mono.error(new IllegalArgumentException("请求体不能为空")))
            .flatMap(baiduConfigService::updateConfig)
            .flatMap(cfg -> ServerResponse.ok().bodyValue(cfg))
            .onErrorResume(EndpointSupport::handleError);
    }

    private Mono<ServerResponse> getBaiduAuthUrl(ServerRequest request) {
        String appKeyOverride = request.queryParam("appKey").orElse(null);
        return baiduOAuthService.buildAuthorizeUrl(appKeyOverride)
            .flatMap(url -> ServerResponse.ok().bodyValue(Map.of("authorizeUrl", url)))
            .onErrorResume(EndpointSupport::handleError);
    }

    private Mono<ServerResponse> exchangeBaiduAuthCode(ServerRequest request) {
        return request.bodyToMono(AuthCodeRequest.class)
            .switchIfEmpty(Mono.error(new IllegalArgumentException("请求体不能为空")))
            .flatMap(body -> baiduOAuthService.exchangeAuthorizationCode(
                body != null ? body.code() : null))
            .flatMap(status -> ServerResponse.ok().bodyValue(status))
            .onErrorResume(EndpointSupport::handleError);
    }

    private Mono<ServerResponse> getBaiduAuthStatus(ServerRequest request) {
        return baiduOAuthService.getAuthStatus()
            .flatMap(status -> ServerResponse.ok().bodyValue(status))
            .onErrorResume(EndpointSupport::handleError);
    }

    private Mono<ServerResponse> testBaiduConnection(ServerRequest request) {
        return baiduStorageProvider.testConnection()
            .flatMap(result -> ServerResponse.ok().bodyValue(result))
            .onErrorResume(EndpointSupport::handleError);
    }

    @Override
    public GroupVersion groupVersion() {
        return EndpointSupport.GROUP_VERSION;
    }
}

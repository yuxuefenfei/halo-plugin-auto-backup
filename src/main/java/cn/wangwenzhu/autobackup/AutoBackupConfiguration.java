package cn.wangwenzhu.autobackup;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.netty.channel.ChannelOption;
import io.netty.handler.timeout.ReadTimeoutHandler;
import io.netty.handler.timeout.WriteTimeoutHandler;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.web.reactive.function.client.ExchangeStrategies;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.netty.http.client.HttpClient;

/**
 * 插件级基础设施 Bean 装配：集中管理 ObjectMapper 与带显式超时的 WebClient，
 * 避免在业务类中散落手动实例化或因远程节点僵死导致上传任务无限挂起，
 * 并通过显式 Bean 名称隔离，防止与 Halo 宿主上下文中的同名/同类型 Bean 冲突。
 */
@Configuration
public class AutoBackupConfiguration {

    public static final String OBJECT_MAPPER_BEAN = "autoBackupObjectMapper";
    public static final String DEFAULT_WEB_CLIENT_BEAN = "autoBackupWebClient";
    public static final String BAIDU_WEB_CLIENT_BEAN = "baiduNetdiskWebClient";

    public static final int CONNECT_TIMEOUT_MS = 10_000;
    public static final Duration DEFAULT_RESPONSE_TIMEOUT = Duration.ofSeconds(30);
    public static final Duration BAIDU_RESPONSE_TIMEOUT = Duration.ofSeconds(120);

    @Bean(OBJECT_MAPPER_BEAN)
    public ObjectMapper autoBackupObjectMapper() {
        return new ObjectMapper()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
    }

    @Bean(DEFAULT_WEB_CLIENT_BEAN)
    public WebClient autoBackupWebClient() {
        return WebClient.builder()
            .clientConnector(new ReactorClientHttpConnector(createHttpClient(DEFAULT_RESPONSE_TIMEOUT)))
            .build();
    }

    @Bean(BAIDU_WEB_CLIENT_BEAN)
    public WebClient baiduNetdiskWebClient() {
        ExchangeStrategies strategies = ExchangeStrategies.builder()
            .codecs(cfg -> cfg.defaultCodecs().maxInMemorySize(2 * 1024 * 1024))
            .build();
        return WebClient.builder()
            .clientConnector(new ReactorClientHttpConnector(createHttpClient(BAIDU_RESPONSE_TIMEOUT)))
            .defaultHeader("User-Agent", "pan.baidu.com")
            .exchangeStrategies(strategies)
            .build();
    }

    private static HttpClient createHttpClient(Duration responseTimeout) {
        long timeoutSeconds = Math.max(1L, responseTimeout.toSeconds());
        return HttpClient.create()
            .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, CONNECT_TIMEOUT_MS)
            .responseTimeout(responseTimeout)
            .doOnConnected(conn -> conn
                .addHandlerLast(new ReadTimeoutHandler(timeoutSeconds, TimeUnit.SECONDS))
                .addHandlerLast(new WriteTimeoutHandler(timeoutSeconds, TimeUnit.SECONDS)));
    }
}

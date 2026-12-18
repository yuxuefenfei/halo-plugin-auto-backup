package cn.wangwenzhu.autobackup;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.reactive.function.client.ExchangeStrategies;
import org.springframework.web.reactive.function.client.WebClient;

/**
 * 插件级基础设施 Bean 装配：集中管理 ObjectMapper 与 WebClient，避免在业务类中散落手动实例化，
 * 并通过显式 Bean 名称隔离，防止与 Halo 宿主上下文中的同名/同类型 Bean 冲突。
 */
@Configuration
public class AutoBackupConfiguration {

    public static final String OBJECT_MAPPER_BEAN = "autoBackupObjectMapper";
    public static final String DEFAULT_WEB_CLIENT_BEAN = "autoBackupWebClient";
    public static final String BAIDU_WEB_CLIENT_BEAN = "baiduNetdiskWebClient";

    @Bean(OBJECT_MAPPER_BEAN)
    public ObjectMapper autoBackupObjectMapper() {
        return new ObjectMapper()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
    }

    @Bean(DEFAULT_WEB_CLIENT_BEAN)
    public WebClient autoBackupWebClient() {
        return WebClient.builder().build();
    }

    @Bean(BAIDU_WEB_CLIENT_BEAN)
    public WebClient baiduNetdiskWebClient() {
        ExchangeStrategies strategies = ExchangeStrategies.builder()
            .codecs(cfg -> cfg.defaultCodecs().maxInMemorySize(2 * 1024 * 1024))
            .build();
        return WebClient.builder()
            .defaultHeader("User-Agent", "pan.baidu.com")
            .exchangeStrategies(strategies)
            .build();
    }
}

package com.example.research.config;

import okhttp3.OkHttpClient;
import org.springframework.boot.web.client.RestClientCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.OkHttp3ClientHttpRequestFactory;

import java.time.Duration;

/**
 * DashScope 调用的 HTTP 超时配置。
 *
 * <h3>为什么要单独配</h3>
 * {@code spring-ai-alibaba} 的 {@code DashScopeApi.Builder} <b>没有 readTimeout 方法</b>
 * （可 javap 验证），所以 {@code application.yml} 里写
 * {@code spring.ai.dashscope.read-timeout} 是<b>无效配置</b>，不会生效。
 * 但 {@code DashScopeApi} 会用容器里的 {@code RestClient.Builder} 来构造 RestClient，
 * 因此这里用 {@link RestClientCustomizer} 统一接管底层 HTTP 客户端。
 *
 * <h3>为什么必须调大</h3>
 * 实测本机上行到 {@code dashscope.aliyuncs.com} 的耗时随请求体大小急剧上升：
 * <pre>
 *   113 字符   →  2.2s
 *   14.6 KB    → 18.2s
 * </pre>
 * Searcher 挂了 MCP 工具回调后请求体很大（仅工具 JSON schema 就几十 KB），
 * 默认超时会在半路把它掐断成 {@code SocketTimeoutException}，
 * 表现出来就是「Planner 偶尔成功、Searcher 永远失败」。
 */
@Configuration
public class HttpTimeoutConfig {

    @Bean
    public RestClientCustomizer dashScopeTimeoutCustomizer() {
        OkHttpClient client = new OkHttpClient.Builder()
                .connectTimeout(Duration.ofSeconds(30))
                .readTimeout(Duration.ofMinutes(5))
                .writeTimeout(Duration.ofMinutes(2))
                .callTimeout(Duration.ofMinutes(6))
                .build();
        return builder -> builder.requestFactory(new OkHttp3ClientHttpRequestFactory(client));
    }
}

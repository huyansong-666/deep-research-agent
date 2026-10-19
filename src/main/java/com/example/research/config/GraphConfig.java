package com.example.research.config;

import com.alibaba.cloud.ai.graph.checkpoint.BaseCheckpointSaver;
import com.alibaba.cloud.ai.graph.checkpoint.savers.MemorySaver;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Checkpoint 配置。生产换 PostgresSaver / RedisSaver。
 *
 * 注意：spring-ai-alibaba-graph-core 1.1.x 里内存版 saver 叫
 * {@code com.alibaba.cloud.ai.graph.checkpoint.savers.MemorySaver}，
 * 旧的 {@code checkpoint.InMemorySaver} 已移除。
 */
@Configuration
public class GraphConfig {

    @Value("${research.graph.checkpointer}")
    private String checkpointerType;

    @Bean
    public BaseCheckpointSaver checkpointer() {
        if ("memory".equalsIgnoreCase(checkpointerType)) {
            return new MemorySaver();
        }
        // 后续可扩展 PostgresSaver / RedisSaver
        return new MemorySaver();
    }
}

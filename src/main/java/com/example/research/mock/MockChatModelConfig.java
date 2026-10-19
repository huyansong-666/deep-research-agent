package com.example.research.mock;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.Embedding;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.embedding.EmbeddingRequest;
import org.springframework.ai.embedding.EmbeddingResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.context.annotation.Profile;

import java.util.ArrayList;
import java.util.List;

/**
 * Mock LLM（仅 bench profile 生效）。
 *
 * 目的：压测的是"调度框架"不是"模型"——用固定延迟 + 各角色固定 JSON 输出的
 * ChatModel 替换真实 DashScope，隔离模型波动，量化框架自身吞吐与延迟分布。
 *
 * 角色识别：按各 Agent system prompt 中的角色关键词匹配。
 */
@Configuration
@Profile("bench")
public class MockChatModelConfig {

    private static final Logger log = LoggerFactory.getLogger(MockChatModelConfig.class);

    @Bean
    @Primary
    public ChatModel mockChatModel(@Value("${bench.mock-latency-ms:50}") long latencyMs) {
        log.info("启用 MockChatModel，固定延迟 {}ms", latencyMs);
        return new MockChatModel(latencyMs);
    }

    /**
     * bench profile 下 EmbeddingModel 也必须打桩，否则压测根本不"隔离"。
     *
     * 实测踩坑：只替换 ChatModel 时，向量召回路仍然走真实的 DashScope embedding 接口。
     * 200 个任务 × 每个子问题 2 条证据 ≈ 2000+ 次 embedding 调用，直接撞上
     * Throttling.RateQuota (HTTP 429)，日志被刷爆，压出来的"框架吞吐/P95"
     * 其实是被外部 API 限流拖出来的，不是框架自身能力。
     */
    @Bean
    @Primary
    public EmbeddingModel mockEmbeddingModel(@Value("${bench.embedding-dimensions:1024}") int dimensions) {
        log.info("启用 MockEmbeddingModel，维度 {}", dimensions);
        return new MockEmbeddingModel(dimensions);
    }

    static class MockChatModel implements ChatModel {

        private final long latencyMs;

        MockChatModel(long latencyMs) {
            this.latencyMs = latencyMs;
        }

        @Override
        public ChatResponse call(Prompt prompt) {
            sleep();
            String text = prompt.getContents();
            return new ChatResponse(List.of(new Generation(new AssistantMessage(replyFor(text)))));
        }

        /** 部分 Spring AI 版本 stream 为抽象方法，兜底实现防编译失败 */
        public reactor.core.publisher.Flux<ChatResponse> stream(Prompt prompt) {
            return reactor.core.publisher.Flux.just(call(prompt));
        }

        private void sleep() {
            try {
                Thread.sleep(latencyMs);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        private String replyFor(String promptText) {
            if (promptText.contains("规划员")) {
                return """
                        {"subQuestions":[
                          {"id":"q1","question":"背景与定义","dependsOn":[],"expectedSource":"官方文档"},
                          {"id":"q2","question":"技术现状","dependsOn":["q1"],"expectedSource":"技术博客"},
                          {"id":"q3","question":"落地案例","dependsOn":["q1"],"expectedSource":"媒体报道"},
                          {"id":"q4","question":"风险与对比","dependsOn":["q2","q3"],"expectedSource":"学术论文"}
                        ]}
                        """;
            }
            if (promptText.contains("评审员")) {
                return """
                        {"verdict":"pass","insufficientIds":[],"feedback":"mock 评审通过"}
                        """;
            }
            if (promptText.contains("撰写员")) {
                return """
                        {"summary":"mock 摘要：这是一次框架压测产物。",
                         "sections":[
                           {"subQuestionId":"q1","title":"背景","content":"mock 内容 [1]","citations":["https://example.com/1"]}
                         ],
                         "citations":[{"url":"https://example.com/1","title":"mock 来源","refNumber":1}]}
                        """;
            }
            // Searcher（含"子问题 ID"）及其他：返回证据数组
            return """
                    [{"url":"https://example.com/a","title":"mock 证据 A","content":"mock 内容 A","relevanceScore":0.9,"quotes":["mock 引用 A"]},
                     {"url":"https://example.com/b","title":"mock 证据 B","content":"mock 内容 B","relevanceScore":0.8,"quotes":["mock 引用 B"]}]
                    """;
        }
    }

    /**
     * 确定性伪随机 Embedding：同一文本永远得到同一向量，已做 L2 归一化
     * （QdrantVectorStore 建集合时用的是 Cosine 距离）。
     */
    static class MockEmbeddingModel implements EmbeddingModel {

        private final int dimensions;

        MockEmbeddingModel(int dimensions) {
            this.dimensions = dimensions;
        }

        @Override
        public EmbeddingResponse call(EmbeddingRequest request) {
            List<Embedding> results = new ArrayList<>();
            int index = 0;
            for (String text : request.getInstructions()) {
                results.add(new Embedding(vectorFor(text), index++));
            }
            return new EmbeddingResponse(results);
        }

        @Override
        public float[] embed(Document document) {
            return vectorFor(document.getText());
        }

        @Override
        public int dimensions() {
            return dimensions;
        }

        private float[] vectorFor(String text) {
            String s = text == null ? "" : text;
            long seed = 1125899906842597L;
            for (int i = 0; i < s.length(); i++) {
                seed = 31 * seed + s.charAt(i);
            }
            java.util.Random random = new java.util.Random(seed);
            float[] vector = new float[dimensions];
            double norm = 0;
            for (int i = 0; i < dimensions; i++) {
                vector[i] = (float) random.nextGaussian();
                norm += (double) vector[i] * vector[i];
            }
            norm = Math.sqrt(norm);
            if (norm > 0) {
                for (int i = 0; i < dimensions; i++) {
                    vector[i] /= (float) norm;
                }
            }
            return vector;
        }
    }
}

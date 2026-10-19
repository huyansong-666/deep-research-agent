package com.example.research.retrieval;

import com.example.research.domain.EvidenceItem;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Qdrant 向量召回路（REST 直连，不用官方 gRPC client——减少依赖与版本兼容面）。
 *
 * 设计决策：
 * - Qdrant 用 Docker 起：docker run -p 6333:6333 qdrant/qdrant
 * - 向量来自 DashScope EmbeddingModel（spring-ai 自动装配）
 * - 任一环不可用（Qdrant 没起 / embedding 失败）→ 降级为仅 BM25 召回，主流程不受影响
 *
 * REST API：https://qdrant.tech/documentation/interfaces/rest/
 */
@Component
public class QdrantVectorStore {

    private static final Logger log = LoggerFactory.getLogger(QdrantVectorStore.class);
    private static final int VECTOR_SIZE = 1024; // dashscope text-embedding-v3 维度

    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5)).build();
    private final ObjectMapper objectMapper = new ObjectMapper();

    private final EmbeddingModel embeddingModel;
    private final String baseUrl;
    private final String collection;
    private final boolean enabled;
    private final AtomicBoolean collectionReady = new AtomicBoolean(false);

    public QdrantVectorStore(
            @Autowired(required = false) EmbeddingModel embeddingModel,
            @Value("${research.retrieval.qdrant.enabled:false}") boolean enabled,
            @Value("${research.retrieval.qdrant.url:http://localhost:6333}") String baseUrl,
            @Value("${research.retrieval.qdrant.collection:evidence}") String collection) {
        this.embeddingModel = embeddingModel;
        this.enabled = enabled;
        this.baseUrl = baseUrl;
        this.collection = collection;
    }

    public boolean available() {
        return enabled && embeddingModel != null;
    }

    public void index(String sessionId, List<EvidenceItem> items) {
        if (!available() || items == null || items.isEmpty()) {
            return;
        }
        try {
            ensureCollection();
            List<Map<String, Object>> points = new ArrayList<>();
            for (EvidenceItem item : items) {
                float[] vector = embeddingModel.embed(item.getTitle() + " " + item.getContent());
                Map<String, Object> payload = new HashMap<>();
                payload.put("sessionId", sessionId);
                payload.put("url", nullToEmpty(item.getUrl()));
                payload.put("title", nullToEmpty(item.getTitle()));
                payload.put("subQuestionId", nullToEmpty(item.getSubQuestionId()));

                Map<String, Object> point = new HashMap<>();
                point.put("id", UUID.nameUUIDFromBytes(
                        (sessionId + item.getUrl()).getBytes()).toString());
                point.put("vector", toList(vector));
                point.put("payload", payload);
                points.add(point);
            }
            put("/collections/" + collection + "/points?wait=true", Map.of("points", points));
        } catch (Exception e) {
            log.warn("Qdrant 写入失败（降级跳过向量路）: {}", e.getMessage());
        }
    }

    /**
     * 向量召回。
     */
    public List<Hit> search(String sessionId, String queryText, int topK) {
        if (!available()) {
            return List.of();
        }
        try {
            float[] vector = embeddingModel.embed(queryText);
            Map<String, Object> body = new HashMap<>();
            body.put("vector", toList(vector));
            body.put("limit", topK);
            body.put("with_payload", true);
            body.put("filter", Map.of("must", List.of(
                    Map.of("key", "sessionId", "match", Map.of("value", sessionId)))));

            Map<String, Object> resp = post("/collections/" + collection + "/points/search", body);
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> results = (List<Map<String, Object>>) resp.getOrDefault("result", List.of());

            List<Hit> hits = new ArrayList<>();
            int rank = 1;
            for (Map<String, Object> r : results) {
                @SuppressWarnings("unchecked")
                Map<String, Object> payload = (Map<String, Object>) r.getOrDefault("payload", Map.of());
                double score = r.get("score") instanceof Number n ? n.doubleValue() : 0.0;
                hits.add(new Hit(
                        String.valueOf(payload.getOrDefault("url", "")),
                        String.valueOf(payload.getOrDefault("title", "")),
                        String.valueOf(payload.getOrDefault("subQuestionId", "")),
                        score,
                        rank++
                ));
            }
            return hits;
        } catch (Exception e) {
            log.warn("Qdrant 检索失败（降级跳过向量路）: {}", e.getMessage());
            return List.of();
        }
    }

    private void ensureCollection() throws Exception {
        if (collectionReady.get()) {
            return;
        }
        try {
            get("/collections/" + collection);
            collectionReady.set(true);
        } catch (Exception notFound) {
            put("/collections/" + collection, Map.of(
                    "vectors", Map.of("size", VECTOR_SIZE, "distance", "Cosine")));
            collectionReady.set(true);
            log.info("Qdrant 集合 {} 已创建（{} 维 Cosine）", collection, VECTOR_SIZE);
        }
    }

    private Map<String, Object> get(String path) throws Exception {
        HttpRequest req = HttpRequest.newBuilder().uri(URI.create(baseUrl + path))
                .timeout(Duration.ofSeconds(10)).GET().build();
        return send(req);
    }

    private Map<String, Object> put(String path, Map<String, Object> body) throws Exception {
        HttpRequest req = HttpRequest.newBuilder().uri(URI.create(baseUrl + path))
                .timeout(Duration.ofSeconds(15))
                .header("Content-Type", "application/json")
                .PUT(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(body)))
                .build();
        return send(req);
    }

    private Map<String, Object> post(String path, Map<String, Object> body) throws Exception {
        HttpRequest req = HttpRequest.newBuilder().uri(URI.create(baseUrl + path))
                .timeout(Duration.ofSeconds(15))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(body)))
                .build();
        return send(req);
    }

    private Map<String, Object> send(HttpRequest req) throws Exception {
        HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() >= 300) {
            throw new IllegalStateException("Qdrant HTTP " + resp.statusCode() + ": "
                    + resp.body().substring(0, Math.min(200, resp.body().length())));
        }
        return objectMapper.readValue(resp.body(), new TypeReference<Map<String, Object>>() {});
    }

    private List<Float> toList(float[] vector) {
        List<Float> list = new ArrayList<>(vector.length);
        for (float v : vector) {
            list.add(v);
        }
        return list;
    }

    private String nullToEmpty(String s) {
        return s == null ? "" : s;
    }

    public record Hit(String url, String title, String subQuestionId, double score, int rank) {}
}

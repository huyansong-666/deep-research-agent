package com.example.research.retrieval;

import com.example.research.domain.EvidenceItem;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 双路召回 + RRF 融合。
 *
 * 关键词路（Lucene BM25）：擅长精确术语匹配
 * 向量路（Qdrant）：擅长语义相似，容忍措辞差异
 * 融合：RRF（Reciprocal Rank Fusion）score = Σ 1/(k + rank)，k=60 为论文常用值；
 * 只依赖两路的排名而非原始分数，规避 BM25 分与向量余弦分不可直接比较的问题。
 */
@Component
public class HybridRetriever {

    private static final Logger log = LoggerFactory.getLogger(HybridRetriever.class);

    /** RRF 常数 k：越大排名靠后的贡献越平滑 */
    static final int RRF_K = 60;

    private final LuceneBm25Store bm25Store;
    private final QdrantVectorStore vectorStore;
    private final int topK;

    public HybridRetriever(LuceneBm25Store bm25Store,
                           QdrantVectorStore vectorStore,
                           @Value("${research.retrieval.top-k:5}") int topK) {
        this.bm25Store = bm25Store;
        this.vectorStore = vectorStore;
        this.topK = topK;
    }

    /** 证据双写：BM25 索引 + 向量索引（向量路不可用自动降级） */
    public void index(String sessionId, List<EvidenceItem> items) {
        bm25Store.index(sessionId, items);
        vectorStore.index(sessionId, items);
    }

    /** 双路召回 + RRF 融合，返回融合排序后的 top-K */
    public List<FusedHit> retrieve(String sessionId, String query) {
        List<LuceneBm25Store.Hit> bm25Hits = bm25Store.search(sessionId, query, topK * 2);
        List<QdrantVectorStore.Hit> vectorHits = vectorStore.search(sessionId, query, topK * 2);
        List<FusedHit> fused = fuse(bm25Hits, vectorHits, RRF_K);
        log.debug("召回融合：bm25 {} 条 + vector {} 条 → 融合 {} 条", bm25Hits.size(), vectorHits.size(), fused.size());
        return fused.stream().limit(topK).toList();
    }

    /**
     * RRF 融合（纯函数，可单测）。
     * 以 url 为去重键；同 url 出现在两路时 RRF 分累加。
     */
    public static List<FusedHit> fuse(List<LuceneBm25Store.Hit> bm25Hits,
                                      List<QdrantVectorStore.Hit> vectorHits,
                                      int k) {
        Map<String, FusedHitBuilder> byUrl = new HashMap<>();

        for (LuceneBm25Store.Hit h : bm25Hits) {
            byUrl.computeIfAbsent(h.url(), u -> new FusedHitBuilder(h.url(), h.title(), h.subQuestionId()))
                    .addRrfScore(1.0 / (k + h.rank()))
                    .hitBy("bm25");
        }
        for (QdrantVectorStore.Hit h : vectorHits) {
            byUrl.computeIfAbsent(h.url(), u -> new FusedHitBuilder(h.url(), h.title(), h.subQuestionId()))
                    .addRrfScore(1.0 / (k + h.rank()))
                    .hitBy("vector");
        }

        List<FusedHit> fused = new ArrayList<>();
        for (FusedHitBuilder b : byUrl.values()) {
            fused.add(b.build());
        }
        fused.sort(java.util.Comparator.comparingDouble(FusedHit::rrfScore).reversed().thenComparing(FusedHit::url, java.util.Comparator.nullsLast(String::compareTo)));
        return fused;
    }

    private static class FusedHitBuilder {
        private final String url;
        private final String title;
        private final String subQuestionId;
        private double rrfScore;
        private final List<String> sources = new ArrayList<>();

        FusedHitBuilder(String url, String title, String subQuestionId) {
            this.url = url;
            this.title = title;
            this.subQuestionId = subQuestionId;
        }

        FusedHitBuilder addRrfScore(double s) {
            this.rrfScore += s;
            return this;
        }

        FusedHitBuilder hitBy(String source) {
            this.sources.add(source);
            return this;
        }

        FusedHit build() {
            return new FusedHit(url, title, subQuestionId, rrfScore, List.copyOf(sources));
        }
    }

    /**
     * @param sources 命中来源：["bm25"]、["vector"] 或 ["bm25","vector"]（双路同中，质量信号最强）
     */
    public record FusedHit(String url, String title, String subQuestionId,
                           double rrfScore, List<String> sources) {}
}


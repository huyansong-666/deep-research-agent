package com.example.research.retrieval;

import com.example.research.domain.EvidenceItem;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class HybridRetrieverTest {

    private LuceneBm25Store.Hit bm25(String url, int rank) {
        return new LuceneBm25Store.Hit(url, "t-" + url, "q1", 10f - rank, rank);
    }

    private QdrantVectorStore.Hit vec(String url, int rank) {
        return new QdrantVectorStore.Hit(url, "t-" + url, "q1", 1.0 - rank * 0.01, rank);
    }

    @Test
    void 双路同中的文档RRF分累加排最前() {
        var bm25 = List.of(bm25("a", 1), bm25("b", 2));
        var vec = List.of(vec("a", 1), vec("c", 2));

        var fused = HybridRetriever.fuse(bm25, vec, 60);

        assertEquals("a", fused.get(0).url());
        assertEquals(List.of("bm25", "vector"), fused.get(0).sources());
        // a: 1/61 + 1/61 ≈ 0.0328；b、c 各 1/62
        assertTrue(fused.get(0).rrfScore() > fused.get(1).rrfScore());
        assertEquals(3, fused.size());
    }

    @Test
    void 单路结果也能融合() {
        var fused = HybridRetriever.fuse(List.of(bm25("a", 1)), List.of(), 60);

        assertEquals(1, fused.size());
        assertEquals(List.of("bm25"), fused.get(0).sources());
    }

    @Test
    void 两路全空返回空() {
        assertTrue(HybridRetriever.fuse(List.of(), List.of(), 60).isEmpty());
    }

    @Test
    void 排名靠后的RRF分更低() {
        var fused = HybridRetriever.fuse(
                List.of(bm25("first", 1), bm25("second", 2), bm25("third", 3)),
                List.of(), 60);

        assertEquals("first", fused.get(0).url());
        assertEquals("second", fused.get(1).url());
        assertEquals("third", fused.get(2).url());
    }
}

class LuceneBm25StoreTest {

    private EvidenceItem item(String url, String title, String content) {
        return new EvidenceItem("q1", url, title, content, 0.9, List.of());
    }

    @Test
    void 写入后可按关键词召回() {
        var store = new LuceneBm25Store();
        store.index("s1", List.of(
                item("u1", "Java 虚拟线程实践", "虚拟线程大幅降低并发编程成本"),
                item("u2", "Go 协程原理", "goroutine 是用户态调度")));

        var hits = store.search("s1", "虚拟线程", 5);

        assertFalse(hits.isEmpty());
        assertEquals("u1", hits.get(0).url());
        assertEquals(1, hits.get(0).rank());
    }

    @Test
    void 会话隔离不串数据() {
        var store = new LuceneBm25Store();
        store.index("s1", List.of(item("u1", "Java 虚拟线程", "内容")));
        store.index("s2", List.of(item("u2", "Java 虚拟线程", "内容")));

        var s1Hits = store.search("s1", "虚拟线程", 5);
        assertEquals(1, s1Hits.size());
        assertEquals("u1", s1Hits.get(0).url());
    }

    @Test
    void 空查询或无命中返回空列表() {
        var store = new LuceneBm25Store();
        store.index("s1", List.of(item("u1", "标题", "内容")));
        assertTrue(store.search("s1", "不存在的词xyz", 5).isEmpty());
    }
}

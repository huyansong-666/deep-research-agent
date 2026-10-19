package com.example.research.retrieval;

import com.example.research.domain.EvidenceItem;
import org.apache.lucene.analysis.standard.StandardAnalyzer;
import org.apache.lucene.document.Document;
import org.apache.lucene.document.Field;
import org.apache.lucene.document.StringField;
import org.apache.lucene.document.TextField;
import org.apache.lucene.index.DirectoryReader;
import org.apache.lucene.index.IndexWriter;
import org.apache.lucene.index.IndexWriterConfig;
import org.apache.lucene.index.Term;
import org.apache.lucene.queryparser.classic.QueryParser;
import org.apache.lucene.search.BooleanClause;
import org.apache.lucene.search.BooleanQuery;
import org.apache.lucene.search.IndexSearcher;
import org.apache.lucene.search.Query;
import org.apache.lucene.search.ScoreDoc;
import org.apache.lucene.search.TermQuery;
import org.apache.lucene.search.TopDocs;
import org.apache.lucene.store.ByteBuffersDirectory;
import org.apache.lucene.store.Directory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import jakarta.annotation.PreDestroy;
import java.util.ArrayList;
import java.util.List;

/**
 * Lucene 内存 BM25 索引（关键词召回路）。
 * Lucene 默认相似度即 BM25Similarity，无需额外配置。
 * 每条证据按 sessionId 隔离，检索时过滤，防止跨研究会话串数据。
 */
@Component
public class LuceneBm25Store {

    private static final Logger log = LoggerFactory.getLogger(LuceneBm25Store.class);

    private final Directory directory;
    private final StandardAnalyzer analyzer;
    private final Object writeLock = new Object();

    public LuceneBm25Store() {
        this.directory = new ByteBuffersDirectory();
        this.analyzer = new StandardAnalyzer();
        // 初始化创建索引（Lucene 要求先有索引才能开 reader）
        try (IndexWriter w = new IndexWriter(directory, new IndexWriterConfig(analyzer))) {
            w.commit();
        } catch (Exception e) {
            throw new IllegalStateException("Lucene 索引初始化失败", e);
        }
    }

    public void index(String sessionId, List<EvidenceItem> items) {
        if (items == null || items.isEmpty()) {
            return;
        }
        synchronized (writeLock) {
            try (IndexWriter writer = new IndexWriter(directory, new IndexWriterConfig(analyzer))) {
                for (EvidenceItem item : items) {
                    Document doc = new Document();
                    doc.add(new StringField("sessionId", sessionId, Field.Store.YES));
                    doc.add(new org.apache.lucene.document.StoredField("url", nullToEmpty(item.getUrl())));
                    doc.add(new org.apache.lucene.document.StoredField("title", nullToEmpty(item.getTitle())));
                    doc.add(new org.apache.lucene.document.StoredField("subQuestionId", nullToEmpty(item.getSubQuestionId())));
                    doc.add(new TextField("content",
                            nullToEmpty(item.getTitle()) + " " + nullToEmpty(item.getContent()), Field.Store.NO));
                    writer.addDocument(doc);
                }
                writer.commit();
            } catch (Exception e) {
                log.warn("Lucene 写入失败（降级不影响主流程）: {}", e.getMessage());
            }
        }
    }

    /**
     * BM25 关键词召回。
     * @return 按相关度降序的命中列表（含 rank 用于 RRF 融合）
     */
    public List<Hit> search(String sessionId, String queryText, int topK) {
        List<Hit> hits = new ArrayList<>();
        try (DirectoryReader reader = DirectoryReader.open(directory)) {
            IndexSearcher searcher = new IndexSearcher(reader);
            QueryParser parser = new QueryParser("content", analyzer);
            Query contentQuery = parser.parse(QueryParser.escape(queryText));

            Query query = new BooleanQuery.Builder()
                    .add(new TermQuery(new Term("sessionId", sessionId)), BooleanClause.Occur.FILTER)
                    .add(contentQuery, BooleanClause.Occur.MUST)
                    .build();

            TopDocs topDocs = searcher.search(query, topK);
            int rank = 1;
            for (ScoreDoc sd : topDocs.scoreDocs) {
                Document doc = searcher.storedFields().document(sd.doc);
                hits.add(new Hit(
                        doc.get("url"),
                        doc.get("title"),
                        doc.get("subQuestionId"),
                        sd.score,
                        rank++
                ));
            }
        } catch (Exception e) {
            log.warn("Lucene 检索失败（返回空结果降级）: {}", e.getMessage());
        }
        return hits;
    }

    @PreDestroy
    public void close() {
        try {
            directory.close();
        } catch (Exception ignored) {
        }
    }

    private String nullToEmpty(String s) {
        return s == null ? "" : s;
    }

    public record Hit(String url, String title, String subQuestionId, float score, int rank) {}
}

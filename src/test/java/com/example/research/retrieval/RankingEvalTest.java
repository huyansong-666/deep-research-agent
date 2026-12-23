package com.example.research.retrieval;

import org.junit.jupiter.api.Test;
import java.nio.file.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class RankingEvalTest {
    static double[] score(List<String> hits, Set<String> gold, int k) {
        Set<String> found = new HashSet<>();
        double rr = 0;
        int rank = 0;
        for (String id : hits.stream().distinct().limit(k).toList()) {
            rank++;
            if (gold.contains(id)) {
                found.add(id);
                if (rr == 0) rr = 1.0 / rank;
            }
        }
        return new double[]{(double) found.size() / gold.size(), rr};
    }

    @Test void metrics() {
        assertArrayEquals(new double[]{0.5,0.5}, score(List.of("x","a","a","b"),Set.of("a","b"),2));
        assertArrayEquals(new double[]{0,0}, score(List.of(),Set.of("a"),5));
    }

    static List<String> ids(String col) {
        return Arrays.stream(col.split(" +")).filter(s -> !s.isBlank()).distinct().toList();
    }

    @Test void compareRankings() throws Exception {
        Path path = Path.of(System.getProperty("ranking.file","eval/ranking-demo.tsv"));
        int k = Integer.getInteger("ranking.k", 5);
        assertTrue(k > 0);
        double[][] totals = new double[3][2];
        int count = 0;
        for (String line : Files.readAllLines(path)) {
            if (line.startsWith("#") || line.isBlank()) continue;
            String[] row = line.split("\\t",-1);
            assertEquals(4,row.length);
            Set<String> gold = new HashSet<>(ids(row[1]));
            assertFalse(gold.isEmpty());
            var a = ids(row[2]);
            var b = ids(row[3]);
            var bm = new ArrayList<LuceneBm25Store.Hit>();
            var vec = new ArrayList<QdrantVectorStore.Hit>();
            for (String id:a) bm.add(new LuceneBm25Store.Hit(id,id,row[0],0,bm.size()+1));
            for (String id:b) vec.add(new QdrantVectorStore.Hit(id,id,row[0],0,vec.size()+1));
            var fused = HybridRetriever.fuse(bm,vec,HybridRetriever.RRF_K).stream()
                    .map(HybridRetriever.FusedHit::url).toList();
            int i = 0;
            for (var hits : List.of(a,b,fused)) {
                double[] m = score(hits,gold,k);
                totals[i][0] += m[0];
                totals[i++][1] += m[1];
            }
            count++;
        }
        assertTrue(count > 0);
        for (int i=0;i<3;i++) System.out.printf(Locale.ROOT,"%s %s n=%d Recall@%d=%.3f MRR@%d=%.3f%n",
                path,List.of("BM25","Vector","RRF").get(i),count,k,totals[i][0]/count,k,totals[i][1]/count);
    }
}

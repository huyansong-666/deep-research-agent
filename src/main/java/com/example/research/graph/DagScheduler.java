package com.example.research.graph;

import com.example.research.domain.ResearchPlan;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * DAG 依赖调度器。
 * 对 Planner 产出的子问题做拓扑分层（Kahn 算法）：
 * 同层内子问题互相无依赖，可并发执行；层间按依赖顺序串行。
 * 检测环路：成环时抛出 DagCycleException，调用方降级串行。
 */
public class DagScheduler {

    private static final Logger log = LoggerFactory.getLogger(DagScheduler.class);

    public static class DagCycleException extends RuntimeException {
        private final List<String> cycleNodes;

        public DagCycleException(List<String> cycleNodes) {
            super("子问题依赖存在环路: " + cycleNodes);
            this.cycleNodes = cycleNodes;
        }

        public List<String> getCycleNodes() {
            return cycleNodes;
        }
    }

    /**
     * 拓扑分层。
     * @return 按依赖顺序排列的层列表，每层是可并发的子问题列表
     * @throws DagCycleException 存在环路时抛出，携带环上节点 id
     */
    public List<List<ResearchPlan.SubQuestion>> schedule(List<ResearchPlan.SubQuestion> subQuestions) {
        Map<String, ResearchPlan.SubQuestion> byId = new LinkedHashMap<>();
        for (ResearchPlan.SubQuestion sq : subQuestions) {
            byId.put(sq.getId(), sq);
        }

        // 入度表：仅统计指向已知节点的依赖（未知依赖 id 容忍，视为无效依赖忽略）
        Map<String, Integer> inDegree = new HashMap<>();
        Map<String, List<String>> dependents = new HashMap<>(); // 上游 -> 下游列表
        for (ResearchPlan.SubQuestion sq : subQuestions) {
            inDegree.put(sq.getId(), 0);
        }
        for (ResearchPlan.SubQuestion sq : subQuestions) {
            List<String> deps = sq.getDependsOn() == null ? List.of() : sq.getDependsOn();
            Set<String> validDeps = new HashSet<>();
            for (String dep : deps) {
                if (byId.containsKey(dep) && !dep.equals(sq.getId()) && validDeps.add(dep)) {
                    inDegree.merge(sq.getId(), 1, Integer::sum);
                    dependents.computeIfAbsent(dep, k -> new ArrayList<>()).add(sq.getId());
                } else if (!byId.containsKey(dep)) {
                    log.warn("子问题 {} 依赖了不存在的 id {}，忽略该依赖", sq.getId(), dep);
                }
            }
        }

        List<List<ResearchPlan.SubQuestion>> layers = new ArrayList<>();
        Deque<String> ready = new ArrayDeque<>();
        for (Map.Entry<String, Integer> e : inDegree.entrySet()) {
            if (e.getValue() == 0) {
                ready.add(e.getKey());
            }
        }

        int processed = 0;
        while (!ready.isEmpty()) {
            int size = ready.size();
            List<ResearchPlan.SubQuestion> layer = new ArrayList<>();
            for (int i = 0; i < size; i++) {
                String id = ready.poll();
                layer.add(byId.get(id));
                processed++;
                for (String next : dependents.getOrDefault(id, List.of())) {
                    int d = inDegree.merge(next, -1, Integer::sum);
                    if (d == 0) {
                        ready.add(next);
                    }
                }
            }
            layers.add(layer);
        }

        if (processed < subQuestions.size()) {
            List<String> cycleNodes = inDegree.entrySet().stream()
                    .filter(e -> e.getValue() > 0)
                    .map(Map.Entry::getKey)
                    .toList();
            throw new DagCycleException(cycleNodes);
        }
        return layers;
    }
}

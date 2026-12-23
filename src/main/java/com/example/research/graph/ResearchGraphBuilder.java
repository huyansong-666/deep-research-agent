package com.example.research.graph;

import com.alibaba.cloud.ai.graph.CompiledGraph;
import com.alibaba.cloud.ai.graph.CompileConfig;
import com.alibaba.cloud.ai.graph.KeyStrategy;
import com.alibaba.cloud.ai.graph.KeyStrategyFactory;
import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.StateGraph;
import com.alibaba.cloud.ai.graph.checkpoint.BaseCheckpointSaver;
import com.alibaba.cloud.ai.graph.action.NodeAction;
import com.alibaba.cloud.ai.graph.checkpoint.config.SaverConfig;
import com.example.research.agent.CriticAgent;
import com.example.research.agent.PlannerAgent;
import com.example.research.agent.SearcherAgent;
import com.example.research.agent.WriterAgent;
import com.example.research.domain.ResearchPlan;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static com.alibaba.cloud.ai.graph.action.AsyncEdgeAction.edge_async;
import static com.alibaba.cloud.ai.graph.action.AsyncNodeAction.node_async;

/**
 * Research Graph 编排。
 * 链路：START → plan → search → critic → (pass → writer | fail → refine → search)
 * 终止条件：critic 通过 / 达到 max-iterations
 */
@Component
public class ResearchGraphBuilder {

    private static final Logger log = LoggerFactory.getLogger(ResearchGraphBuilder.class);

    @Value("${research.graph.max-iterations:3}")
    private int maxIterations;

    private final PlannerAgent planner;
    private final SearcherAgent searcher;
    private final CriticAgent critic;
    private final WriterAgent writer;
    private final BaseCheckpointSaver checkpointer;

    public ResearchGraphBuilder(PlannerAgent planner, SearcherAgent searcher,
                                CriticAgent critic, WriterAgent writer,
                                BaseCheckpointSaver checkpointer) {
        this.planner = planner;
        this.searcher = searcher;
        this.critic = critic;
        this.writer = writer;
        this.checkpointer = checkpointer;
    }

    public CompiledGraph build() throws Exception {
        KeyStrategyFactory keyStrategyFactory = () -> {
            Map<String, KeyStrategy> map = new HashMap<>();
            map.put("sessionId", KeyStrategy.REPLACE);
            map.put("question", KeyStrategy.REPLACE);
            map.put("plan", KeyStrategy.REPLACE);
            map.put("evidence", KeyStrategy.APPEND);
            map.put("iteration", KeyStrategy.REPLACE);
            map.put("criticVerdict", KeyStrategy.REPLACE);
            map.put("criticFeedback", KeyStrategy.REPLACE);
            map.put("insufficientIds", KeyStrategy.REPLACE);
            map.put("report", KeyStrategy.REPLACE);
            map.put("tokenBudgetExhausted", KeyStrategy.REPLACE);
            map.put("tokensUsed", KeyStrategy.REPLACE);
            return map;
        };

        StateGraph graph = new StateGraph("deep-research", keyStrategyFactory);

        NodeAction planNode = state -> {
            log.info(">>> plan 节点");
            return planner.plan(state.data());
        };
        NodeAction searchNode = state -> {
            log.info(">>> search 节点");
            return searcher.search(state.data());
        };
        NodeAction criticNode = state -> {
            log.info(">>> critic 节点");
            return critic.evaluate(state.data());
        };
        NodeAction refineNode = state -> {
            log.info(">>> refine 节点（补充子问题）");
            return planner.refine(state.data());
        };
        NodeAction writerNode = state -> {
            log.info(">>> writer 节点");
            return writer.write(state.data());
        };

        graph.addNode("plan", node_async(planNode));
        graph.addNode("search", node_async(searchNode));
        graph.addNode("critic", node_async(criticNode));
        graph.addNode("refine", node_async(refineNode));
        graph.addNode("writer", node_async(writerNode));

        graph.addEdge(StateGraph.START, "plan");
        graph.addEdge("plan", "search");
        graph.addEdge("search", "critic");

        // Critic 路由：Token 熔断 → 直达 writer（降级报告）；通过 → writer；不通过 → refine（最大轮次保护）
        graph.addConditionalEdges("critic",
                edge_async(state -> {
                    boolean exhausted = (boolean) state.data().getOrDefault("tokenBudgetExhausted", false);
                    if (exhausted) {
                        log.warn("Token 预算熔断，跳过 refine 直达 writer 生成降级报告");
                        return "writer";
                    }
                    String verdict = (String) state.data().getOrDefault("criticVerdict", "fail");
                    int iter = (int) state.data().getOrDefault("iteration", 0);
                    if ("pass".equals(verdict) || iter >= maxIterations) {
                        return "writer";
                    }
                    return "refine";
                }),
                Map.of("writer", "writer", "refine", "refine"));

        graph.addEdge("refine", "search");
        graph.addEdge("writer", StateGraph.END);

        return graph.compile(CompileConfig.builder()
                .saverConfig(SaverConfig.builder().register(checkpointer).build())
                .build());
    }
}

package com.example.research.controller;

import com.alibaba.cloud.ai.graph.CompiledGraph;
import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.example.research.domain.ResearchReport;
import com.example.research.graph.ResearchGraphBuilder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/**
 * 提供同步 / 流式两种调用入口。
 */
@RestController
@RequestMapping("/api/research")
public class ResearchController {

    private static final Logger log = LoggerFactory.getLogger(ResearchController.class);

    private final CompiledGraph graph;
    private final com.example.research.metrics.ResearchMetrics metrics;
    private final com.example.research.api.IdempotencyService idempotencyService;
    private final com.example.research.guard.TokenBudgetGuard tokenBudgetGuard;
    private final com.example.research.tool.ActionFingerprintGuard fingerprintGuard;
    private final com.fasterxml.jackson.databind.ObjectMapper objectMapper = new com.fasterxml.jackson.databind.ObjectMapper();

    public ResearchController(ResearchGraphBuilder builder,
                              com.example.research.metrics.ResearchMetrics metrics,
                              com.example.research.api.IdempotencyService idempotencyService,
                              com.example.research.guard.TokenBudgetGuard tokenBudgetGuard,
                              com.example.research.tool.ActionFingerprintGuard fingerprintGuard) throws Exception {
        this.graph = builder.build();
        this.metrics = metrics;
        this.idempotencyService = idempotencyService;
        this.tokenBudgetGuard = tokenBudgetGuard;
        this.fingerprintGuard = fingerprintGuard;
    }

    public record ResearchRequest(String question) {}

    @PostMapping(value = "/run", produces = MediaType.APPLICATION_JSON_VALUE)
    public org.springframework.http.ResponseEntity<?> run(@RequestBody ResearchRequest req) throws Exception {
        // 幂等拦截：相同问题的重复提交
        var acquire = idempotencyService.acquire(req.question());
        if (acquire == com.example.research.api.IdempotencyService.AcquireResult.IN_FLIGHT) {
            if (idempotencyService.isDone(req.question())) {
                // 已完成的相同请求：幂等回放
                var cached = idempotencyService.lookupResult(req.question());
                if (cached.isPresent()) {
                    return org.springframework.http.ResponseEntity.ok()
                            .header("X-Idempotent-Replay", "true")
                            .contentType(MediaType.APPLICATION_JSON)
                            .body(cached.get());
                }
            }
            // 相同请求正在执行中：409 冲突
            return org.springframework.http.ResponseEntity.status(409)
                    .body(Map.of("error", "相同问题的研究请求正在执行中", "status", 409));
        }

        metrics.recordRequest();
        long start = metrics.startNanos();
        String threadId = UUID.randomUUID().toString();
        Map<String, Object> input = new HashMap<>();
        input.put("question", req.question());
        // 会话标识贯穿全链路：token 预算、动作指纹、检索索引都按它隔离
        input.put("sessionId", threadId);

        RunnableConfig config = RunnableConfig.builder().threadId(threadId).build();
        OverAllState state;
        try {
            state = graph.invoke(input, config)
                    .orElseThrow(() -> new IllegalStateException("Graph 执行未返回状态"));
        } catch (Exception e) {
            // 失败必须释放 IN_FLIGHT 标记，否则相同问题在 TTL 内会一直被误判 409
            idempotencyService.release(req.question());
            throw e;
        } finally {
            if (tokenBudgetGuard.isOverCostBudget(threadId)) {
                log.warn("[{}] 本次研究估算成本超出单任务预算", threadId);
            }
            tokenBudgetGuard.clearSession(threadId);
            fingerprintGuard.clearSession(threadId);
        }
        metrics.recordE2e(start);

        ResearchReport report = state.<ResearchReport>value("report").orElse(null);
        Map<String, Object> resp = new HashMap<>();
        resp.put("threadId", threadId);
        resp.put("report", report);
        resp.put("iteration", state.data().getOrDefault("iteration", 0));
        resp.put("tokensUsed", state.data().getOrDefault("tokensUsed", 0));
        resp.put("degraded", state.data().getOrDefault("tokenBudgetExhausted", false));

        // 写入幂等结果，供后续相同请求回放
        try {
            idempotencyService.complete(req.question(), objectMapper.writeValueAsString(resp));
        } catch (Exception e) {
            // 幂等结果写失败不影响本次响应
        }
        return org.springframework.http.ResponseEntity.ok(resp);
    }

    @PostMapping(value = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<String> stream(@RequestBody ResearchRequest req) {
        String threadId = UUID.randomUUID().toString();
        Map<String, Object> input = new HashMap<>();
        input.put("question", req.question());
        input.put("sessionId", threadId);

        Sinks.Many<String> sink = Sinks.many().unicast().onBackpressureBuffer();
        RunnableConfig config = RunnableConfig.builder().threadId(threadId).build();

        // 异步执行，结果推送到 sink
        new Thread(() -> {
            try {
                OverAllState state = graph.invoke(input, config)
                        .orElseThrow(() -> new IllegalStateException("Graph 执行未返回状态"));
                ResearchReport report = state.<ResearchReport>value("report").orElse(null);
                // 必须序列化成 JSON 再发：ResearchReport 没有重写 toString()，
                // 直接写 "data: " + report 会让客户端收到 com.example.research.domain.ResearchReport@1a2b3c
                sink.tryEmitNext("event: complete\ndata: " + objectMapper.writeValueAsString(report) + "\n\n");
                sink.tryEmitComplete();
            } catch (Exception e) {
                // SSE 以换行分帧，错误信息里的换行必须压平，否则会把一帧拆成两帧
                String msg = String.valueOf(e.getMessage()).replaceAll("[\\r\\n]+", " ");
                sink.tryEmitNext("event: error\ndata: " + msg + "\n\n");
                sink.tryEmitComplete();
            } finally {
                tokenBudgetGuard.clearSession(threadId);
                fingerprintGuard.clearSession(threadId);
            }
        }).start();

        return sink.asFlux();
    }
}

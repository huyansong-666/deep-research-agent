package com.example.research.bench;

import com.alibaba.cloud.ai.graph.CompiledGraph;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.example.research.graph.ResearchGraphBuilder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.CommandLineRunner;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 调度框架压测 Runner（仅 bench profile 生效）。
 *
 * 与 MockChatModel 配合：压的是 Graph 调度框架本身（节点编排、状态合并、
 * DAG 分层并发、guard 检查）的吞吐与延迟，不含真实模型/搜索网络开销。
 *
 * 用法：
 *   mvn spring-boot:run -Dspring-boot.run.profiles=bench
 * 可选参数（application.yml 或 -D）：
 *   bench.total=200  bench.concurrency=20  bench.mock-latency-ms=50  bench.exit=true
 */
@Component
@Profile("bench")
public class BenchRunner implements CommandLineRunner {

    private static final Logger log = LoggerFactory.getLogger(BenchRunner.class);

    private final ResearchGraphBuilder graphBuilder;
    private final com.example.research.guard.TokenBudgetGuard tokenBudgetGuard;
    private final com.example.research.tool.ActionFingerprintGuard fingerprintGuard;

    @Value("${bench.total:200}")
    private int total;

    @Value("${bench.concurrency:20}")
    private int concurrency;

    @Value("${bench.exit:true}")
    private boolean exitAfterBench;

    public BenchRunner(ResearchGraphBuilder graphBuilder,
                       com.example.research.guard.TokenBudgetGuard tokenBudgetGuard,
                       com.example.research.tool.ActionFingerprintGuard fingerprintGuard) {
        this.graphBuilder = graphBuilder;
        this.tokenBudgetGuard = tokenBudgetGuard;
        this.fingerprintGuard = fingerprintGuard;
    }

    @Override
    public void run(String... args) throws Exception {
        log.info("========== 框架压测开始：total={}, concurrency={} ==========", total, concurrency);
        CompiledGraph graph = graphBuilder.build();

        ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor();
        CountDownLatch ready = new CountDownLatch(concurrency);
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger index = new AtomicInteger();
        AtomicInteger success = new AtomicInteger();
        AtomicInteger failed = new AtomicInteger();
        List<Long> latencies = Collections.synchronizedList(new ArrayList<>());

        for (int i = 0; i < concurrency; i++) {
            pool.submit(() -> {
                ready.countDown();
                try {
                    start.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
                while (true) {
                    int n = index.getAndIncrement();
                    if (n >= total) {
                        break;
                    }
                    long t0 = System.nanoTime();
                    String sessionId = "bench-" + n;
                    Map<String, Object> input = new HashMap<>();
                    input.put("question", "bench-question-" + n);
                    input.put("sessionId", sessionId);
                    try {
                        graph.invoke(input,
                                        RunnableConfig.builder().threadId(UUID.randomUUID().toString()).build())
                                .orElseThrow(() -> new IllegalStateException("Graph 执行未返回状态"));
                        success.incrementAndGet();
                        latencies.add(System.nanoTime() - t0);
                    } catch (Exception e) {
                        failed.incrementAndGet();
                        log.warn("第 {} 次调用失败: {}", n, e.getMessage());
                    } finally {
                        tokenBudgetGuard.clearSession(sessionId);
                        fingerprintGuard.clearSession(sessionId);
                    }
                }
            });
        }

        ready.await();
        long benchStart = System.nanoTime();
        start.countDown();
        pool.shutdown();
        boolean finished = pool.awaitTermination(10, TimeUnit.MINUTES);
        long benchElapsedNanos = System.nanoTime() - benchStart;

        if (!finished) {
            log.error("压测超时未完成");
        }

        printReport(success.get(), failed.get(), benchElapsedNanos, latencies);

        if (exitAfterBench) {
            System.exit(failed.get() == 0 ? 0 : 1);
        }
    }

    private void printReport(int success, int failed, long elapsedNanos, List<Long> latencies) {
        double elapsedSeconds = elapsedNanos / 1_000_000_000.0;
        double throughput = elapsedSeconds > 0 ? success / elapsedSeconds : 0;

        List<Long> sorted = new ArrayList<>(latencies);
        Collections.sort(sorted);
        long p50 = percentile(sorted, 0.50);
        long p95 = percentile(sorted, 0.95);
        long p99 = percentile(sorted, 0.99);
        long avg = sorted.isEmpty() ? 0 : sorted.stream().mapToLong(Long::longValue).sum() / sorted.size();

        String report = """

                ==================== 框架压测报告 ====================
                请求总数:        %d
                成功:            %d
                失败:            %d
                总耗时:          %.2f s
                吞吐:            %.1f tasks/s
                延迟 avg:        %d ms
                延迟 P50:        %d ms
                延迟 P95:        %d ms
                延迟 P99:        %d ms
                =====================================================
                """.formatted(success + failed, success, failed, elapsedSeconds,
                throughput, avg / 1_000_000, p50 / 1_000_000, p95 / 1_000_000, p99 / 1_000_000);

        System.out.println(report);
    }

    private long percentile(List<Long> sorted, double p) {
        if (sorted.isEmpty()) {
            return 0;
        }
        int idx = (int) Math.ceil(p * sorted.size()) - 1;
        return sorted.get(Math.max(0, Math.min(idx, sorted.size() - 1)));
    }
}

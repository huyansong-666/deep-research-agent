package com.example.research.metrics;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.springframework.stereotype.Component;

import java.util.concurrent.TimeUnit;

/**
 * 研究系统核心指标（Micrometer → /actuator/prometheus）。
 *
 * research.requests.total        研究请求总量
 * research.e2e.seconds           端到端耗时分布（P95 从这里算）
 * research.tokens.total          估算 token 消耗总量
 * research.budget.circuit.total  Token 熔断次数
 * research.guard.intercepts.total{decision=REDIRECT|TRUNCATE}  动作指纹拦截次数
 */
@Component
public class ResearchMetrics {

    private final MeterRegistry registry;
    private final Counter requests;
    private final Counter tokens;
    private final Counter circuits;
    private final Timer e2e;

    public ResearchMetrics(MeterRegistry registry) {
        this.registry = registry;
        this.requests = Counter.builder("research.requests.total")
                .description("研究请求总量").register(registry);
        this.tokens = Counter.builder("research.tokens.total")
                .description("估算 token 消耗总量").register(registry);
        this.circuits = Counter.builder("research.budget.circuit.total")
                .description("Token 熔断次数").register(registry);
        this.e2e = Timer.builder("research.e2e.seconds")
                .description("端到端耗时")
                .publishPercentiles(0.5, 0.95, 0.99)
                .register(registry);
    }

    public void recordRequest() {
        requests.increment();
    }

    public void recordTokens(long n) {
        tokens.increment(n);
    }

    public void recordCircuit() {
        circuits.increment();
    }

    /** decision: REDIRECT / TRUNCATE */
    public void recordIntercept(String decision) {
        Counter.builder("research.guard.intercepts.total")
                .tag("decision", decision)
                .description("动作指纹拦截次数")
                .register(registry)
                .increment();
    }

    public long startNanos() {
        return System.nanoTime();
    }

    public void recordE2e(long startNanos) {
        e2e.record(System.nanoTime() - startNanos, TimeUnit.NANOSECONDS);
    }
}

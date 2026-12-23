package com.example.research.guard;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 双重 Token 熔断器（请求级 + 会话级）。
 *
 * 请求级：单次 LLM 调用估算 token 超过上限 → 记日志告警。
 * （字符估算粒度粗，不做硬拦截，只作异常调用的事后排查线索。）
 * 会话级：一次研究请求累计 token 超过上限 → 熔断，后续不再检索，
 * 已采集证据直接交 Writer 生成降级报告（部分结论 + 信息缺口标注）。
 *
 * 同时按 prompt / completion 分开统计，供成本估算（research.cost.*）。
 *
 * token 估算：无法稳定拿到各模型 usage 元数据时按字符数估算（中英文混合约 2 字符 ≈ 1 token），
 * 偏保守（估算值偏大），熔断方向宁可早不可晚。
 */
@Component
public class TokenBudgetGuard {

    private static final Logger log = LoggerFactory.getLogger(TokenBudgetGuard.class);

    private static final int CHARS_PER_TOKEN = 2;

    /** 与 application.yml 的 research.cost.* 默认值保持一致（测试便捷构造使用） */
    private static final double DEFAULT_COST_PER_PROMPT_TOKEN = 0.0003;
    private static final double DEFAULT_COST_PER_COMPLETION_TOKEN = 0.0006;
    private static final double DEFAULT_PER_TASK_BUDGET_YUAN = 0.5;

    private final long requestTokenLimit;
    private final long sessionTokenLimit;
    private final double costPerPromptToken;
    private final double costPerCompletionToken;
    private final double perTaskBudgetYuan;
    private final com.example.research.metrics.ResearchMetrics metrics;

    private final java.util.Set<String> tripped = ConcurrentHashMap.newKeySet();

    private boolean trip(String id) {
        if (tripped.add(id) && metrics != null) metrics.recordCircuit();
        return true;
    }

    // Estimates exclude hidden tool messages. In-flight calls may finish after a trip.
    public boolean allowPrompt(String id, String prompt) {
        if (isExhausted(id)) return false;
        long input = estimateTokens(prompt);
        if (input > requestTokenLimit || getSessionUsage(id) + input > sessionTokenLimit) {
            trip(id);
            return false;
        }
        return true;
    }

    private final Map<String, AtomicLong> sessionUsage = new ConcurrentHashMap<>();
    private final Map<String, AtomicLong> sessionPromptTokens = new ConcurrentHashMap<>();
    private final Map<String, AtomicLong> sessionCompletionTokens = new ConcurrentHashMap<>();

    /**
     * 注意：本类有两个构造器（Spring 用的这个 + 测试便捷那个），
     * 必须显式 @Autowired 告诉 Spring 选哪个，否则容器找不到无参构造直接启动失败。
     */
    @org.springframework.beans.factory.annotation.Autowired
    public TokenBudgetGuard(
            @Value("${research.budget.request-token-limit:20000}") long requestTokenLimit,
            @Value("${research.budget.session-token-limit:80000}") long sessionTokenLimit,
            @Value("${research.cost.cost-prompt-tokens:0.0003}") double costPerPromptToken,
            @Value("${research.cost.cost-completion-tokens:0.0006}") double costPerCompletionToken,
            @Value("${research.cost.per-task-budget-yuan:0.5}") double perTaskBudgetYuan,
            @org.springframework.beans.factory.annotation.Autowired(required = false)
            com.example.research.metrics.ResearchMetrics metrics) {
        this.requestTokenLimit = requestTokenLimit;
        this.sessionTokenLimit = sessionTokenLimit;
        this.costPerPromptToken = costPerPromptToken;
        this.costPerCompletionToken = costPerCompletionToken;
        this.perTaskBudgetYuan = perTaskBudgetYuan;
        this.metrics = metrics;
    }

    /** 测试用便捷构造 */
    public TokenBudgetGuard(long requestTokenLimit, long sessionTokenLimit) {
        this(requestTokenLimit, sessionTokenLimit,
                DEFAULT_COST_PER_PROMPT_TOKEN, DEFAULT_COST_PER_COMPLETION_TOKEN,
                DEFAULT_PER_TASK_BUDGET_YUAN, null);
    }

    /**
     * 记录一次 LLM 调用的消耗。
     * @return true 表示会话预算已耗尽（熔断）
     */
    public boolean recordUsage(String sessionId, String promptText, String responseText) {
        long promptTokens = estimateTokens(promptText);
        long completionTokens = estimateTokens(responseText);
        long tokens = promptTokens + completionTokens;

        if (tokens > requestTokenLimit) {
            log.warn("[{}] 单次调用估算 {} tokens 超过请求级上限 {}", sessionId, tokens, requestTokenLimit);
        }

        sessionPromptTokens.computeIfAbsent(sessionId, k -> new AtomicLong()).addAndGet(promptTokens);
        sessionCompletionTokens.computeIfAbsent(sessionId, k -> new AtomicLong()).addAndGet(completionTokens);
        long total = sessionUsage.computeIfAbsent(sessionId, k -> new AtomicLong()).addAndGet(tokens);
        if (metrics != null) {
            metrics.recordTokens(tokens);
        }
        if (total > sessionTokenLimit || tokens > requestTokenLimit) {
            log.warn("[{}] 触发预算限制，累计 {} tokens，会话上限 {}", sessionId, total, sessionTokenLimit);
            return trip(sessionId);
        }
        return false;
    }

    public boolean isExhausted(String sessionId) {
        AtomicLong used = sessionUsage.get(sessionId);
        return tripped.contains(sessionId) || used != null && used.get() > sessionTokenLimit;
    }

    public long getSessionUsage(String sessionId) {
        AtomicLong used = sessionUsage.get(sessionId);
        return used == null ? 0 : used.get();
    }

    /** 会话估算成本（元）：prompt / completion 分开计价 */
    public double getSessionCostYuan(String sessionId) {
        long prompt = sessionPromptTokens.getOrDefault(sessionId, new AtomicLong()).get();
        long completion = sessionCompletionTokens.getOrDefault(sessionId, new AtomicLong()).get();
        return prompt * costPerPromptToken + completion * costPerCompletionToken;
    }

    /** 本次研究是否超出单任务成本预算 */
    public boolean isOverCostBudget(String sessionId) {
        return getSessionCostYuan(sessionId) > perTaskBudgetYuan;
    }

    /** 会话结束清理，防内存泄漏 */
    public void clearSession(String sessionId) {
        tripped.remove(sessionId);
        sessionUsage.remove(sessionId);
        sessionPromptTokens.remove(sessionId);
        sessionCompletionTokens.remove(sessionId);
    }

    public long estimateTokens(String text) {
        if (text == null || text.isEmpty()) {
            return 0;
        }
        return (text.length() + CHARS_PER_TOKEN - 1) / CHARS_PER_TOKEN;
    }
}


package com.example.research.tool;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HexFormat;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 工具循环调用拦截器（动作指纹 + 滑动窗口）。
 *
 * 问题：LLM Agent 在工具结果不满足预期时，容易用相同参数反复调同一工具陷入死循环，
 * 烧 token 且无进展。
 *
 * 方案：对调用参数做规范化（key 排序、大小写/空白归一）后哈希，生成"动作指纹"；
 * 按会话维护滑动窗口，窗口内同一指纹出现次数达到阈值即拦截；
 * 拦截次数超上限则强制截断该动作。
 *
 * 生效点有两个：
 * 1. 工具级：GuardedToolCallback 包住每个 MCP 工具回调，LLM 的每次真实工具调用都会过 check()；
 * 2. 子问题级：SearcherAgent.searchOne 入口，拦截 refine 回环中产出的等价重复子问题。
 */
@Component
public class ActionFingerprintGuard {

    private static final Logger log = LoggerFactory.getLogger(ActionFingerprintGuard.class);

    public enum Decision { ALLOW, REDIRECT, TRUNCATE }

    public record CheckResult(Decision decision, String fingerprint, int hitCount) {
        public boolean allowed() {
            return decision == Decision.ALLOW;
        }
    }

    private static final class Window {
        final Deque<String> fingerprints = new ArrayDeque<>();
        final Map<String, AtomicInteger> counts = new ConcurrentHashMap<>();
        final AtomicInteger redirectCount = new AtomicInteger();
    }

    private final Map<String, Window> sessions = new ConcurrentHashMap<>();

    private final int windowSize;
    private final int duplicateThreshold;
    private final int maxRedirects;
    private final com.example.research.metrics.ResearchMetrics metrics;

    /** 同样有两个构造器，必须显式 @Autowired（见 TokenBudgetGuard 的说明） */
    @org.springframework.beans.factory.annotation.Autowired
    public ActionFingerprintGuard(
            @org.springframework.beans.factory.annotation.Value("${research.guard.window-size:8}") int windowSize,
            @org.springframework.beans.factory.annotation.Value("${research.guard.duplicate-threshold:2}") int duplicateThreshold,
            @org.springframework.beans.factory.annotation.Value("${research.guard.max-redirects:3}") int maxRedirects,
            @org.springframework.beans.factory.annotation.Autowired(required = false)
            com.example.research.metrics.ResearchMetrics metrics) {
        this.windowSize = windowSize;
        this.duplicateThreshold = duplicateThreshold;
        this.maxRedirects = maxRedirects;
        this.metrics = metrics;
    }

    /** 测试用便捷构造 */
    public ActionFingerprintGuard(int windowSize, int duplicateThreshold, int maxRedirects) {
        this(windowSize, duplicateThreshold, maxRedirects, null);
    }

    /**
     * 检查一次工具调用是否放行。
     *
     * @param sessionId 研究会话 id（一次研究请求一个）
     * @param toolName  工具名
     * @param args      调用参数（任意 key-value）
     */
    public synchronized CheckResult check(String sessionId, String toolName, Map<String, Object> args) {
        Window window = sessions.computeIfAbsent(sessionId, k -> new Window());
        String fingerprint = fingerprint(toolName, args);

        int hits = window.counts.computeIfAbsent(fingerprint, k -> new AtomicInteger()).incrementAndGet();
        window.fingerprints.addLast(fingerprint);
        if (window.fingerprints.size() > windowSize) {
            String evicted = window.fingerprints.pollFirst();
            AtomicInteger c = window.counts.get(evicted);
            if (c != null && c.decrementAndGet() <= 0) {
                window.counts.remove(evicted);
            }
        }

        if (hits >= duplicateThreshold) {
            int redirects = window.redirectCount.incrementAndGet();
            if (redirects > maxRedirects) {
                log.warn("[{}] 动作指纹 {} 重复 {} 次且重试超限，强制截断", sessionId, fingerprint, hits);
                if (metrics != null) {
                    metrics.recordIntercept("TRUNCATE");
                }
                return new CheckResult(Decision.TRUNCATE, fingerprint, hits);
            }
            log.info("[{}] 动作指纹 {} 重复 {} 次，拦截并注入换路引导（第 {} 次）", sessionId, fingerprint, hits, redirects);
            if (metrics != null) {
                metrics.recordIntercept("REDIRECT");
            }
            return new CheckResult(Decision.REDIRECT, fingerprint, hits);
        }
        return new CheckResult(Decision.ALLOW, fingerprint, hits);
    }

    /** 会话结束清理，防内存泄漏 */
    public void clearSession(String sessionId) {
        sessions.remove(sessionId);
    }

    /**
     * 参数规范化 + 哈希。
     * 规范化规则：key 字典序排序（TreeMap）、值转小写、连续空白压缩为单空格、去首尾空白。
     * 保证语义等价的参数生成同一指纹。
     */
    public String fingerprint(String toolName, Map<String, Object> args) {
        TreeMap<String, String> normalized = new TreeMap<>();
        if (args != null) {
            for (Map.Entry<String, Object> e : args.entrySet()) {
                String value = e.getValue() == null ? "" : e.getValue().toString();
                normalized.put(e.getKey(), value.toLowerCase().replaceAll("\\s+", " ").trim());
            }
        }
        StringBuilder sb = new StringBuilder(toolName).append('|');
        normalized.forEach((k, v) -> sb.append(k).append('=').append(v).append(';'));
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(sb.toString().getBytes(StandardCharsets.UTF_8));
            // 取前 8 字节足够区分，缩短日志长度
            return HexFormat.of().formatHex(digest, 0, 8);
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 不可用", e);
        }
    }
}

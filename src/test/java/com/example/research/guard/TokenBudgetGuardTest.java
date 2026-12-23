package com.example.research.guard;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class TokenBudgetGuardTest {
    @Test void requestOverrunStopsOnlyItsSession() {
        var g = new TokenBudgetGuard(10, 100);
        assertTrue(g.recordUsage("a", "x".repeat(20), "yy"));
        assertFalse(g.allowPrompt("a", "ok"));
        assertTrue(g.allowPrompt("b", "ok"));
        g.clearSession("a");
        assertTrue(g.allowPrompt("a", "ok"));
    }

    @Test void promptPreflightChecksBothLimits() {
        var g = new TokenBudgetGuard(10, 15);
        assertFalse(g.allowPrompt("a", "x".repeat(22)));
        assertFalse(g.recordUsage("b", "x".repeat(20), ""));
        assertTrue(g.allowPrompt("b", "x".repeat(10)));
        assertFalse(g.allowPrompt("b", "x".repeat(12)));
    }

    @Test
    void 字符估算token约两字符一个() {
        var guard = new TokenBudgetGuard(1000, 10000);
        assertEquals(50, guard.estimateTokens("a".repeat(100)));
        assertEquals(0, guard.estimateTokens(null));
        assertEquals(0, guard.estimateTokens(""));
    }

    @Test
    void 会话累计未超上限不熔断() {
        var guard = new TokenBudgetGuard(1000, 10000);
        boolean tripped = guard.recordUsage("s1", "a".repeat(200), "b".repeat(200));
        assertFalse(tripped);
        assertFalse(guard.isExhausted("s1"));
        assertEquals(200, guard.getSessionUsage("s1"));
    }

    @Test
    void 会话级超限触发熔断() {
        var guard = new TokenBudgetGuard(100000, 500); // 请求级放宽，会话级仅 500
        guard.recordUsage("s1", "a".repeat(400), "b".repeat(400)); // 400 tokens
        boolean tripped = guard.recordUsage("s1", "a".repeat(400), "b".repeat(400)); // 再 400

        assertTrue(tripped);
        assertTrue(guard.isExhausted("s1"));
    }

    @Test
    void 会话隔离() {
        var guard = new TokenBudgetGuard(1000, 500);
        guard.recordUsage("s1", "a".repeat(800), "b".repeat(800)); // 800 tokens，s1 熔断
        assertTrue(guard.isExhausted("s1"));
        assertFalse(guard.isExhausted("s2"));
        assertEquals(0, guard.getSessionUsage("s2"));
    }

    @Test
    void 清理会话后重新计数() {
        var guard = new TokenBudgetGuard(1000, 500);
        guard.recordUsage("s1", "a".repeat(800), "b".repeat(800));
        assertTrue(guard.isExhausted("s1"));

        guard.clearSession("s1");
        assertFalse(guard.isExhausted("s1"));
        assertEquals(0, guard.getSessionUsage("s1"));
    }
}

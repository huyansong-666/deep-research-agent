package com.example.research.tool;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class ActionFingerprintGuardTest {

    private ActionFingerprintGuard newGuard() {
        // window=8, 重复阈值=2, 最大重定向=3
        return new ActionFingerprintGuard(8, 2, 3);
    }

    @Test
    void 首次调用放行() {
        var guard = newGuard();
        var r = guard.check("s1", "search", Map.of("query", "java 虚拟线程"));
        assertEquals(ActionFingerprintGuard.Decision.ALLOW, r.decision());
        assertEquals(1, r.hitCount());
    }

    @Test
    void 相同参数第二次命中拦截重定向() {
        var guard = newGuard();
        guard.check("s1", "search", Map.of("query", "java 虚拟线程"));
        var r = guard.check("s1", "search", Map.of("query", "java 虚拟线程"));

        assertEquals(ActionFingerprintGuard.Decision.REDIRECT, r.decision());
        assertEquals(2, r.hitCount());
    }

    @Test
    void 规范化等价参数生成同一指纹() {
        var guard = newGuard();
        // 大小写不同、多余空白、key 顺序不同 → 同一指纹
        String f1 = guard.fingerprint("search", Map.of("query", "Java   虚拟线程 ", "max", 5));
        String f2 = guard.fingerprint("search", Map.of("max", 5, "query", "java 虚拟线程"));
        assertEquals(f1, f2);
    }

    @Test
    void 不同参数不同指纹() {
        var guard = newGuard();
        String f1 = guard.fingerprint("search", Map.of("query", "java"));
        String f2 = guard.fingerprint("search", Map.of("query", "golang"));
        assertNotEquals(f1, f2);
    }

    @Test
    void 重定向超限后强制截断() {
        var guard = newGuard();
        // 重复阈值 2、最大重定向 3：第 2/3/4 次 REDIRECT，第 5 次 TRUNCATE
        guard.check("s1", "search", Map.of("query", "x"));                    // ALLOW
        assertEquals(ActionFingerprintGuard.Decision.REDIRECT,
                guard.check("s1", "search", Map.of("query", "x")).decision());
        assertEquals(ActionFingerprintGuard.Decision.REDIRECT,
                guard.check("s1", "search", Map.of("query", "x")).decision());
        assertEquals(ActionFingerprintGuard.Decision.REDIRECT,
                guard.check("s1", "search", Map.of("query", "x")).decision());
        assertEquals(ActionFingerprintGuard.Decision.TRUNCATE,
                guard.check("s1", "search", Map.of("query", "x")).decision());
    }

    @Test
    void 会话隔离互不影响() {
        var guard = newGuard();
        guard.check("s1", "search", Map.of("query", "x"));
        var r = guard.check("s2", "search", Map.of("query", "x"));
        assertEquals(ActionFingerprintGuard.Decision.ALLOW, r.decision());
    }

    @Test
    void 滑动窗口滑出后旧指纹不再计数() {
        var guard = new ActionFingerprintGuard(3, 2, 3); // 窗口只有 3
        guard.check("s1", "search", Map.of("query", "x"));
        // 用 3 个不同动作把 x 挤出窗口
        guard.check("s1", "search", Map.of("query", "a"));
        guard.check("s1", "search", Map.of("query", "b"));
        guard.check("s1", "search", Map.of("query", "c"));

        var r = guard.check("s1", "search", Map.of("query", "x"));
        assertEquals(ActionFingerprintGuard.Decision.ALLOW, r.decision());
        assertEquals(1, r.hitCount());
    }

    @Test
    void 清理会话后重新开始计数() {
        var guard = newGuard();
        guard.check("s1", "search", Map.of("query", "x"));
        guard.clearSession("s1");
        var r = guard.check("s1", "search", Map.of("query", "x"));
        assertEquals(1, r.hitCount());
    }
}

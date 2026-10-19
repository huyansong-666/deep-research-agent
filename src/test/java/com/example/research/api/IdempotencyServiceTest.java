package com.example.research.api;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class IdempotencyServiceTest {

    /** 无 Redis 构造 → 走本地 Caffeine 降级路径 */
    private IdempotencyService localOnly() {
        return new IdempotencyService(null, 1);
    }

    @Test
    void 首次获取执行权成功() {
        var svc = localOnly();
        assertEquals(IdempotencyService.AcquireResult.NEW, svc.acquire("问题A"));
    }

    @Test
    void 相同问题重复提交被拦截() {
        var svc = localOnly();
        svc.acquire("问题A");
        assertEquals(IdempotencyService.AcquireResult.IN_FLIGHT, svc.acquire("问题A"));
    }

    @Test
    void 规范化等价的问题视为同一请求() {
        var svc = localOnly();
        svc.acquire("Java  虚拟线程 ");
        assertEquals(IdempotencyService.AcquireResult.IN_FLIGHT, svc.acquire("java 虚拟线程"));
    }

    @Test
    void 不同问题互不影响() {
        var svc = localOnly();
        svc.acquire("问题A");
        assertEquals(IdempotencyService.AcquireResult.NEW, svc.acquire("问题B"));
    }

    @Test
    void 完成后结果可回放() {
        var svc = localOnly();
        svc.acquire("问题A");
        assertFalse(svc.isDone("问题A"));

        svc.complete("问题A", "{\"report\":\"ok\"}");
        assertTrue(svc.isDone("问题A"));
        assertEquals("{\"report\":\"ok\"}", svc.lookupResult("问题A").orElseThrow());
    }

    @Test
    void 未完成的查询结果为空() {
        var svc = localOnly();
        assertTrue(svc.lookupResult("没提交过").isEmpty());
    }
}

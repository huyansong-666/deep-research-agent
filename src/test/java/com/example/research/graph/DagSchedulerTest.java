package com.example.research.graph;

import com.example.research.domain.ResearchPlan;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class DagSchedulerTest {

    private final DagScheduler scheduler = new DagScheduler();

    private ResearchPlan.SubQuestion sq(String id, String... deps) {
        return new ResearchPlan.SubQuestion(id, "问题-" + id, List.of(deps), "博客");
    }

    @Test
    void 无依赖全部并入同一层() {
        List<List<ResearchPlan.SubQuestion>> layers = scheduler.schedule(
                List.of(sq("q1"), sq("q2"), sq("q3")));

        assertEquals(1, layers.size());
        assertEquals(3, layers.get(0).size());
    }

    @Test
    void 链式依赖分成多层且顺序正确() {
        // q1 <- q2 <- q3
        List<List<ResearchPlan.SubQuestion>> layers = scheduler.schedule(
                List.of(sq("q3", "q2"), sq("q1"), sq("q2", "q1")));

        assertEquals(3, layers.size());
        assertEquals("q1", layers.get(0).get(0).getId());
        assertEquals("q2", layers.get(1).get(0).getId());
        assertEquals("q3", layers.get(2).get(0).getId());
    }

    @Test
    void 菱形依赖中间层并发() {
        // q1 上游；q2/q3 同层并发；q4 依赖 q2+q3
        List<List<ResearchPlan.SubQuestion>> layers = scheduler.schedule(
                List.of(sq("q1"), sq("q2", "q1"), sq("q3", "q1"), sq("q4", "q2", "q3")));

        assertEquals(3, layers.size());
        assertEquals(2, layers.get(1).size()); // q2、q3 同层可并发
        assertEquals("q4", layers.get(2).get(0).getId());
    }

    @Test
    void 环路抛出异常并携带环节点() {
        // q1 -> q2 -> q3 -> q1 成环
        DagScheduler.DagCycleException ex = assertThrows(DagScheduler.DagCycleException.class, () ->
                scheduler.schedule(List.of(sq("q1", "q3"), sq("q2", "q1"), sq("q3", "q2"))));

        assertEquals(3, ex.getCycleNodes().size());
        assertTrue(ex.getCycleNodes().containsAll(List.of("q1", "q2", "q3")));
    }

    @Test
    void 自依赖忽略不成环() {
        List<List<ResearchPlan.SubQuestion>> layers = scheduler.schedule(
                List.of(sq("q1", "q1"), sq("q2")));

        assertEquals(1, layers.size());
        assertEquals(2, layers.get(0).size());
    }

    @Test
    void 依赖不存在的id被忽略不阻断() {
        List<List<ResearchPlan.SubQuestion>> layers = scheduler.schedule(
                List.of(sq("q1", "ghost"), sq("q2")));

        assertEquals(1, layers.size());
        assertEquals(2, layers.get(0).size());
    }

    @Test
    void 部分成环时环上节点全部上报() {
        // q1/q2 成环，q3 无依赖正常
        DagScheduler.DagCycleException ex = assertThrows(DagScheduler.DagCycleException.class, () ->
                scheduler.schedule(List.of(sq("q1", "q2"), sq("q2", "q1"), sq("q3"))));

        assertEquals(2, ex.getCycleNodes().size());
        assertFalse(ex.getCycleNodes().contains("q3"));
    }
}

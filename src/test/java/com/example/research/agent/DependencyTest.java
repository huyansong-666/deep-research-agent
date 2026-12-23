package com.example.research.agent;
import com.example.research.domain.*;
import java.util.List;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class DependencyTest {
    @Test void restrictDependenciesAndFlagMissing() {
        var q = new ResearchPlan.SubQuestion("c","compare",List.of("a","b"),"");
        String ctx = SearcherAgent.dependencyContext(q,List.of(
            new EvidenceItem("a","url","title","revenue",1,List.of()),
            new EvidenceItem("d","other","title","unrelated",1,List.of())));
        assertTrue(ctx.contains("revenue"));
        assertTrue(ctx.contains("b: 暂无证据"));
        assertFalse(ctx.contains("unrelated"));
    }
    @Test void capAndSkipIndependent() {
        var q = new ResearchPlan.SubQuestion("c","compare",null,"");
        var rows = List.of(new EvidenceItem("a","url","title","x".repeat(8000),1,List.of()));
        assertEquals("", SearcherAgent.dependencyContext(q,rows));
        q.setDependsOn(List.of("a"));
        assertTrue(SearcherAgent.dependencyContext(q,rows).length() < 700);
    }
}
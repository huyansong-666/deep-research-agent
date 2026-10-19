package com.example.research;

import com.example.research.tool.SourceDeduplicationTool;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 纯单元测试：不依赖 Spring 上下文（无需 DASHSCOPE_API_KEY / MCP 环境即可跑） */
class SourceDeduplicationToolTest {

    private final SourceDeduplicationTool tool = new SourceDeduplicationTool();

    @Test
    void normalizeUrlStripsTrackingParams() {
        String a = tool.normalizeUrl("https://Example.com/path/?utm_source=x&id=1&gclid=abc");
        String b = tool.normalizeUrl("https://example.com/path?id=1");
        assertEquals("example.com/path?id=1", a);
        assertEquals(b, a);
    }

    @Test
    void isDuplicateByNormalizedUrl() {
        assertTrue(tool.isDuplicate(
                "https://foo.com/a?utm_source=x",
                "Title A",
                "https://foo.com/a",
                "Title A"
        ));
    }

    @Test
    void differentUrlsNotDuplicate() {
        assertNotEquals(true, tool.isDuplicate(
                "https://foo.com/a",
                "Title A",
                "https://bar.com/b",
                "Title B"
        ));
    }
}

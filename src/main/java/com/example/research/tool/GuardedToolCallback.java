package com.example.research.tool;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;

import java.util.Map;

/**
 * 包在 MCP 工具回调外层的死循环拦截器。
 *
 * LLM 每一次真实工具调用都会经过这里：按 sessionId（来自 ToolContext，
 * 由调用方在 prompt 的 toolContext 中传入）+ 工具名 + 规范化参数指纹，
 * 交给 ActionFingerprintGuard 决策：
 * - ALLOW：直接放行
 * - REDIRECT：放行，但在工具结果前注入换路提示，引导 LLM 更换检索策略
 * - TRUNCATE：不调真实工具，直接返回拦截说明，切断死循环
 */
public class GuardedToolCallback implements ToolCallback {

    private final ToolCallback delegate;
    private final ActionFingerprintGuard guard;
    private final ObjectMapper objectMapper = new ObjectMapper();

    public GuardedToolCallback(ToolCallback delegate, ActionFingerprintGuard guard) {
        this.delegate = delegate;
        this.guard = guard;
    }

    @Override
    public ToolDefinition getToolDefinition() {
        return delegate.getToolDefinition();
    }

    @Override
    public String call(String toolInput) {
        return call(toolInput, null);
    }

    @Override
    public String call(String toolInput, ToolContext toolContext) {
        String sessionId = "global";
        if (toolContext != null && toolContext.getContext().get("sessionId") instanceof String s) {
            sessionId = s;
        }
        var result = guard.check(sessionId, getToolDefinition().name(), parseArgs(toolInput));
        if (result.decision() == ActionFingerprintGuard.Decision.TRUNCATE) {
            return "[系统拦截] 你已多次用相同或等价的参数调用本工具且无进展，本次调用已被截断。"
                    + "禁止重复相同检索，请基于已有信息作答。";
        }
        String output = delegate.call(toolInput, toolContext);
        if (result.decision() == ActionFingerprintGuard.Decision.REDIRECT) {
            return "[系统提示] 你此前已用等价参数检索过。若结果不理想，后续调用必须更换检索词或信息源。\n"
                    + output;
        }
        return output;
    }

    /** 工具入参是 JSON 字符串，解析成 Map 供指纹规范化；解析失败按原文兜底 */
    private Map<String, Object> parseArgs(String toolInput) {
        try {
            return objectMapper.readValue(toolInput, new TypeReference<Map<String, Object>>() {});
        } catch (Exception e) {
            return Map.of("raw", toolInput == null ? "" : toolInput);
        }
    }
}

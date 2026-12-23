package com.example.research.agent;

import com.example.research.domain.EvidenceItem;
import com.example.research.domain.ResearchPlan;
import com.example.research.util.ResourceUtil;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Critic Agent：自研二开点。
 * 评判每个子问题的证据是否充分，不足时打回 Planner 补充。
 */
@Component
public class CriticAgent {

    private final ChatClient chatClient;
    private final ResourceUtil resourceUtil;
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final com.example.research.guard.TokenBudgetGuard tokenBudgetGuard;

    public CriticAgent(ChatClient.Builder builder, ResourceUtil resourceUtil,
                       com.example.research.guard.TokenBudgetGuard tokenBudgetGuard) {
        this.chatClient = builder
                .defaultSystem(resourceUtil.read("prompts/critic.md"))
                .build();
        this.resourceUtil = resourceUtil;
        this.tokenBudgetGuard = tokenBudgetGuard;
    }

    public Map<String, Object> evaluate(Map<String, Object> state) {
        ResearchPlan plan = (ResearchPlan) state.get("plan");
        List<EvidenceItem> evidence = (List<EvidenceItem>) state.get("evidence");
        int iteration = (int) state.get("iteration");

        String prompt = String.format("""
                研究问题：%s
                研究计划：%s
                当前证据：%s
                当前迭代轮次：%d

                对每个子问题判断证据是否充分：
                - SUFFICIENT: 证据充分，可撰写报告
                - INSUFFICIENT: 证据不足，需要补充搜索

                输出严格 JSON：
                {
                  "verdict": "pass" | "fail",
                  "insufficientIds": ["q1", "q3"],
                  "feedback": "整体反馈，指出哪些维度需要补充"
                }
                """,
                plan.getOriginalQuestion(),
                resourceUtil.toJson(plan.getSubQuestions()),
                summarizeEvidence(evidence),
                iteration);

        if (!tokenBudgetGuard.allowPrompt(sessionId(state), prompt))
            return Map.of("tokenBudgetExhausted", true, "criticVerdict", "fail");
        String response = chatClient.prompt()
                .user(prompt)
                .call()
                .content();
        if (tokenBudgetGuard.recordUsage(sessionId(state), prompt, response))
            return Map.of("tokenBudgetExhausted", true, "criticVerdict", "fail");

        try {
            String json = extractJson(response);
            Map<String, Object> map = objectMapper.readValue(json, new TypeReference<Map<String, Object>>() {});
            String verdict = (String) map.getOrDefault("verdict", "fail");
            String feedback = (String) map.getOrDefault("feedback", "");

            Map<String, Object> result = new HashMap<>();
            result.put("criticVerdict", verdict);
            result.put("criticFeedback", feedback);
            result.put("insufficientIds", map.getOrDefault("insufficientIds", List.of()));
            return result;
        } catch (Exception e) {
            // 解析失败默认通过，避免无限循环
            return Map.of("criticVerdict", "pass", "criticFeedback", "解析失败默认通过", "insufficientIds", List.of());
        }
    }

    /** 证据摘要走 objectMapper 序列化：标题带引号/换行也不会破坏 prompt 里的 JSON 结构 */
    private String summarizeEvidence(List<EvidenceItem> evidence) {
        if (evidence == null || evidence.isEmpty()) {
            return "[]";
        }
        List<Map<String, Object>> brief = new ArrayList<>();
        for (EvidenceItem e : evidence) {
            Map<String, Object> m = new HashMap<>();
            m.put("id", e.getSubQuestionId());
            m.put("title", e.getTitle());
            m.put("score", e.getRelevanceScore());
            brief.add(m);
        }
        return resourceUtil.toJson(brief);
    }

    private String sessionId(Map<String, Object> state) {
        Object sid = state.get("sessionId");
        if (sid instanceof String s && !s.isBlank()) {
            return s;
        }
        ResearchPlan plan = (ResearchPlan) state.get("plan");
        return plan == null ? "global" : plan.getOriginalQuestion();
    }

    private String extractJson(String text) {
        int start = text.indexOf('{');
        int end = text.lastIndexOf('}');
        if (start >= 0 && end > start) {
            return text.substring(start, end + 1);
        }
        return "{}";
    }
}

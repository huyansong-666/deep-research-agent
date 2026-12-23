package com.example.research.agent;

import com.example.research.domain.ResearchPlan;
import com.example.research.util.ResourceUtil;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Planner Agent：把研究问题拆成 3-7 个子问题，定义依赖关系。
 * 同时支持基于 Critic 反馈的 refine。
 */
@Component
public class PlannerAgent {

    private final ChatClient chatClient;
    private final ResourceUtil resourceUtil;
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final com.example.research.guard.TokenBudgetGuard tokenBudgetGuard;

    public PlannerAgent(ChatClient.Builder builder, ResourceUtil resourceUtil,
                        com.example.research.guard.TokenBudgetGuard tokenBudgetGuard) {
        this.chatClient = builder
                .defaultSystem(resourceUtil.read("prompts/planner.md"))
                .build();
        this.resourceUtil = resourceUtil;
        this.tokenBudgetGuard = tokenBudgetGuard;
    }

    /**
     * 首次规划。
     */
    public Map<String, Object> plan(Map<String, Object> state) {
        String question = (String) state.get("question");
        String prompt = "请针对以下研究问题进行规划：\n\n" + question;

        if (!tokenBudgetGuard.allowPrompt(sessionId(state), prompt)) {
            return Map.of("plan", new ResearchPlan((String) state.get("question"), List.of()),
                    "iteration", state.getOrDefault("iteration", 0), "tokenBudgetExhausted", true);
        }
        String json = chatClient.prompt()
                .user(prompt)
                .call()
                .content();
        tokenBudgetGuard.recordUsage(sessionId(state), prompt, json);

        ResearchPlan plan = parsePlan(json, question);
        return Map.of("plan", plan, "iteration", 0);
    }

    /**
     * 基于 Critic 反馈补充子问题。
     */
    public Map<String, Object> refine(Map<String, Object> state) {
        ResearchPlan plan = (ResearchPlan) state.get("plan");
        String criticFeedback = (String) state.get("criticFeedback");
        int iteration = (int) state.get("iteration");

        String prompt = String.format("""
                原研究问题：%s

                当前研究计划：
                %s

                Critic 评判反馈：
                %s

                请在原计划基础上补充缺失的子问题。
                输出严格 JSON 格式，不要包含其他说明。
                """,
                plan.getOriginalQuestion(),
                planToJson(plan),
                criticFeedback);

        if (!tokenBudgetGuard.allowPrompt(sessionId(state), prompt)) {
            return Map.of("plan", new ResearchPlan((String) state.get("question"), List.of()),
                    "iteration", state.getOrDefault("iteration", 0), "tokenBudgetExhausted", true);
        }
        String json = chatClient.prompt()
                .user(prompt)
                .call()
                .content();
        tokenBudgetGuard.recordUsage(sessionId(state), prompt, json);

        ResearchPlan refined = parsePlan(json, plan.getOriginalQuestion());
        // 按 id 合并新旧计划：LLM 若只输出新增子问题，原计划子问题不丢；同 id 以新输出为准
        Map<String, ResearchPlan.SubQuestion> merged = new LinkedHashMap<>();
        for (ResearchPlan.SubQuestion sq : plan.getSubQuestions()) {
            merged.put(sq.getId(), sq);
        }
        for (ResearchPlan.SubQuestion sq : refined.getSubQuestions()) {
            merged.put(sq.getId(), sq);
        }
        refined.setSubQuestions(new ArrayList<>(merged.values()));
        refined.setIteration(iteration + 1);
        return Map.of("plan", refined, "iteration", iteration + 1);
    }

    private ResearchPlan parsePlan(String json, String question) {
        try {
            // 提取 JSON 块
            String extracted = extractJson(json);
            Map<String, Object> map = objectMapper.readValue(extracted, new TypeReference<Map<String, Object>>() {});
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> subs = (List<Map<String, Object>>) map.getOrDefault("subQuestions", List.of());

            List<ResearchPlan.SubQuestion> subQuestions = subs.stream()
                    .map(s -> new ResearchPlan.SubQuestion(
                            (String) s.get("id"),
                            (String) s.get("question"),
                            (List<String>) s.getOrDefault("dependsOn", List.of()),
                            (String) s.get("expectedSource")))
                    .toList();

            return new ResearchPlan(question, subQuestions);
        } catch (Exception e) {
            throw new RuntimeException("Planner 解析失败: " + e.getMessage() + "\n原始输出: " + json, e);
        }
    }

    private String planToJson(ResearchPlan plan) {
        return resourceUtil.toJson(plan);
    }

    private String sessionId(Map<String, Object> state) {
        Object sid = state.get("sessionId");
        if (sid instanceof String s && !s.isBlank()) {
            return s;
        }
        return String.valueOf(state.get("question"));
    }

    private String extractJson(String text) {
        int start = text.indexOf('{');
        int end = text.lastIndexOf('}');
        if (start >= 0 && end > start) {
            return text.substring(start, end + 1);
        }
        return text;
    }
}

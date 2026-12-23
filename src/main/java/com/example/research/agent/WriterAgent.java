package com.example.research.agent;

import com.example.research.domain.EvidenceItem;
import com.example.research.domain.ResearchPlan;
import com.example.research.domain.ResearchReport;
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
 * Writer Agent：把所有证据按子问题结构化组织成最终报告，含引用。
 */
@Component
public class WriterAgent {

    private final ChatClient chatClient;
    private final ResourceUtil resourceUtil;
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final com.example.research.retrieval.HybridRetriever hybridRetriever;
    private final com.example.research.guard.TokenBudgetGuard tokenBudgetGuard;

    public WriterAgent(ChatClient.Builder builder, ResourceUtil resourceUtil,
                       com.example.research.retrieval.HybridRetriever hybridRetriever,
                       com.example.research.guard.TokenBudgetGuard tokenBudgetGuard) {
        this.chatClient = builder
                .defaultSystem(resourceUtil.read("prompts/writer.md"))
                .build();
        this.resourceUtil = resourceUtil;
        this.hybridRetriever = hybridRetriever;
        this.tokenBudgetGuard = tokenBudgetGuard;
    }

    public Map<String, Object> write(Map<String, Object> state) {
        ResearchPlan plan = (ResearchPlan) state.get("plan");
        List<EvidenceItem> evidence = (List<EvidenceItem>) state.get("evidence");
        int iteration = (int) state.getOrDefault("iteration", 0);
        boolean degraded = (boolean) state.getOrDefault("tokenBudgetExhausted", false);
        String sessionId = sessionId(state);

        // 双路召回补充：按研究问题从 BM25+向量融合索引捞 top 证据，补齐 Writer 视野
        //（Searcher 传入的证据按子问题组织，召回可按语义跨子问题关联）
        String recalledNote = "";
        try {
            var recalled = hybridRetriever.retrieve(sessionId, plan.getOriginalQuestion());
            if (!recalled.isEmpty()) {
                StringBuilder sb = new StringBuilder("\n补充召回证据（双路融合排序，优先参考双路同中的来源）：\n");
                for (var hit : recalled) {
                    sb.append("- [").append(String.join("+", hit.sources())).append("] ")
                            .append(hit.title()).append(" (").append(hit.url()).append(")\n");
                }
                recalledNote = sb.toString();
            }
        } catch (Exception e) {
            // 召回失败降级：仅用 state 中证据写作
        }

        String degradedNote = degraded ? """
                ⚠ 重要：本次研究因 Token 预算熔断提前终止检索，证据可能不完整。你必须：
                1. 在摘要开头明确标注"本报告为预算熔断下的降级产物"
                2. 每个证据不足的章节末尾标注【信息缺口：说明缺什么】
                3. 禁止编造没有证据支撑的内容
                """ : "";

        String prompt = String.format("""
                研究问题：%s
                子问题清单：%s
                证据清单：%s
                %s
                请基于以上证据撰写完整研究报告。要求：
                1. 顶部 200 字摘要
                2. 每个子问题一个章节，引用证据用 [1][2] 标注
                3. 末尾输出完整引用列表

                严格 JSON 格式输出：
                {
                  "summary": "...",
                  "sections": [
                    {"subQuestionId": "q1", "title": "...", "content": "...", "citations": ["url1", "url2"]}
                  ],
                  "citations": [
                    {"url": "...", "title": "...", "refNumber": 1}
                  ]
                }
                """,
                plan.getOriginalQuestion(),
                resourceUtil.toJson(plan.getSubQuestions()),
                resourceUtil.toJson(evidence),
                degradedNote + recalledNote);

        if (degraded || !tokenBudgetGuard.allowPrompt(sessionId, prompt)) {
            List<ResearchReport.Citation> refs = new ArrayList<>();
            if (evidence != null) for (var item : evidence) {
                if (item.getUrl() != null && !item.getUrl().isBlank())
                    refs.add(new ResearchReport.Citation(item.getUrl(), item.getTitle(), refs.size() + 1));
            }
            var partial = new ResearchReport(plan.getOriginalQuestion(),
                    "已触发 Token 预算限制，停止模型调用。以下为已收集的来源，尚未完成综合分析。",
                    List.of(), refs, tokenBudgetGuard.getSessionCostYuan(sessionId), tokenBudgetGuard.getSessionUsage(sessionId));
            return Map.of("report", partial, "tokenBudgetExhausted", true, "tokensUsed", tokenBudgetGuard.getSessionUsage(sessionId));
        }
        String response = chatClient.prompt()
                .user(prompt)
                .call()
                .content();
        boolean over = tokenBudgetGuard.recordUsage(sessionId, prompt, response);
        // 用量与成本以 guard 的会话统计为准（覆盖 plan/search/critic/write 全链路）
        long tokensUsed = tokenBudgetGuard.getSessionUsage(sessionId);
        double costYuan = tokenBudgetGuard.getSessionCostYuan(sessionId);

        try {
            String json = extractJson(response);
            Map<String, Object> map = objectMapper.readValue(json, new TypeReference<Map<String, Object>>() {});

            List<ResearchReport.Section> sections = new ArrayList<>();
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> secList = (List<Map<String, Object>>) map.getOrDefault("sections", List.of());
            for (Map<String, Object> s : secList) {
                sections.add(new ResearchReport.Section(
                        (String) s.get("subQuestionId"),
                        (String) s.get("title"),
                        (String) s.get("content"),
                        (List<String>) s.getOrDefault("citations", List.of())
                ));
            }

            List<ResearchReport.Citation> citations = new ArrayList<>();
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> citList = (List<Map<String, Object>>) map.getOrDefault("citations", List.of());
            for (Map<String, Object> c : citList) {
                citations.add(new ResearchReport.Citation(
                        (String) c.get("url"),
                        (String) c.get("title"),
                        toInt(c.get("refNumber"))
                ));
            }

            ResearchReport report = new ResearchReport(
                    plan.getOriginalQuestion(),
                    (String) map.getOrDefault("summary", ""),
                    sections,
                    citations,
                    costYuan,
                    tokensUsed
            );
            return Map.of("report", report, "iteration", iteration, "tokenBudgetExhausted", over, "tokensUsed", tokensUsed);
        } catch (Exception e) {
            // 解析失败返回占位报告
            ResearchReport fallback = new ResearchReport(
                    plan.getOriginalQuestion(),
                    "报告生成失败: " + e.getMessage(),
                    List.of(),
                    List.of(),
                    costYuan,
                    tokensUsed
            );
            return Map.of("report", fallback, "tokenBudgetExhausted", over, "tokensUsed", tokensUsed);
        }
    }

    private String sessionId(Map<String, Object> state) {
        Object sid = state.get("sessionId");
        if (sid instanceof String s && !s.isBlank()) {
            return s;
        }
        ResearchPlan plan = (ResearchPlan) state.get("plan");
        return plan == null ? "global" : plan.getOriginalQuestion();
    }

    private int toInt(Object o) {
        if (o == null) return 0;
        if (o instanceof Number n) return n.intValue();
        try { return Integer.parseInt(o.toString()); } catch (Exception e) { return 0; }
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


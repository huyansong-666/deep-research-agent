package com.example.research.domain;

import java.util.List;

/**
 * 最终研究报告。Writer Agent 产出。
 */
public class ResearchReport {
    private String question;
    private String summary;
    private List<Section> sections;
    private List<Citation> citations;
    /** 估算成本（元），prompt/completion 分开计价，来自 TokenBudgetGuard */
    private double totalCost;
    private long totalTokens;

    public ResearchReport() {}

    public ResearchReport(String question, String summary, List<Section> sections, List<Citation> citations, double totalCost, long totalTokens) {
        this.question = question;
        this.summary = summary;
        this.sections = sections;
        this.citations = citations;
        this.totalCost = totalCost;
        this.totalTokens = totalTokens;
    }

    public String getQuestion() { return question; }
    public void setQuestion(String question) { this.question = question; }
    public String getSummary() { return summary; }
    public void setSummary(String summary) { this.summary = summary; }
    public List<Section> getSections() { return sections; }
    public void setSections(List<Section> sections) { this.sections = sections; }
    public List<Citation> getCitations() { return citations; }
    public void setCitations(List<Citation> citations) { this.citations = citations; }
    public double getTotalCost() { return totalCost; }
    public void setTotalCost(double totalCost) { this.totalCost = totalCost; }
    public long getTotalTokens() { return totalTokens; }
    public void setTotalTokens(long totalTokens) { this.totalTokens = totalTokens; }

    public static class Section {
        private String subQuestionId;
        private String title;
        private String content;
        private List<String> citations;

        public Section() {}

        public Section(String subQuestionId, String title, String content, List<String> citations) {
            this.subQuestionId = subQuestionId;
            this.title = title;
            this.content = content;
            this.citations = citations;
        }

        public String getSubQuestionId() { return subQuestionId; }
        public void setSubQuestionId(String subQuestionId) { this.subQuestionId = subQuestionId; }
        public String getTitle() { return title; }
        public void setTitle(String title) { this.title = title; }
        public String getContent() { return content; }
        public void setContent(String content) { this.content = content; }
        public List<String> getCitations() { return citations; }
        public void setCitations(List<String> citations) { this.citations = citations; }
    }

    public static class Citation {
        private String url;
        private String title;
        private int refNumber;

        public Citation() {}

        public Citation(String url, String title, int refNumber) {
            this.url = url;
            this.title = title;
            this.refNumber = refNumber;
        }

        public String getUrl() { return url; }
        public void setUrl(String url) { this.url = url; }
        public String getTitle() { return title; }
        public void setTitle(String title) { this.title = title; }
        public int getRefNumber() { return refNumber; }
        public void setRefNumber(int refNumber) { this.refNumber = refNumber; }
    }
}

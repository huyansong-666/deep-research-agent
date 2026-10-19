package com.example.research.domain;

import java.util.List;

/**
 * 单条证据。Searcher Agent 产出。
 */
public class EvidenceItem {
    private String subQuestionId;
    private String url;
    private String title;
    private String content;
    private double relevanceScore;
    private List<String> quotes;

    public EvidenceItem() {}

    public EvidenceItem(String subQuestionId, String url, String title, String content, double relevanceScore, List<String> quotes) {
        this.subQuestionId = subQuestionId;
        this.url = url;
        this.title = title;
        this.content = content;
        this.relevanceScore = relevanceScore;
        this.quotes = quotes;
    }

    public String getSubQuestionId() { return subQuestionId; }
    public void setSubQuestionId(String subQuestionId) { this.subQuestionId = subQuestionId; }
    public String getUrl() { return url; }
    public void setUrl(String url) { this.url = url; }
    public String getTitle() { return title; }
    public void setTitle(String title) { this.title = title; }
    public String getContent() { return content; }
    public void setContent(String content) { this.content = content; }
    public double getRelevanceScore() { return relevanceScore; }
    public void setRelevanceScore(double relevanceScore) { this.relevanceScore = relevanceScore; }
    public List<String> getQuotes() { return quotes; }
    public void setQuotes(List<String> quotes) { this.quotes = quotes; }
}

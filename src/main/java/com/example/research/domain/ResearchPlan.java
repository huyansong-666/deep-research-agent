package com.example.research.domain;

import java.util.List;

/**
 * 研究计划。Planner Agent 产出。
 */
public class ResearchPlan {
    private String originalQuestion;
    private List<SubQuestion> subQuestions;
    private int iteration = 0;

    public ResearchPlan() {}

    public ResearchPlan(String originalQuestion, List<SubQuestion> subQuestions) {
        this.originalQuestion = originalQuestion;
        this.subQuestions = subQuestions;
    }

    public String getOriginalQuestion() { return originalQuestion; }
    public void setOriginalQuestion(String originalQuestion) { this.originalQuestion = originalQuestion; }
    public List<SubQuestion> getSubQuestions() { return subQuestions; }
    public void setSubQuestions(List<SubQuestion> subQuestions) { this.subQuestions = subQuestions; }
    public int getIteration() { return iteration; }
    public void setIteration(int iteration) { this.iteration = iteration; }

    public static class SubQuestion {
        private String id;
        private String question;
        private List<String> dependsOn;
        private String expectedSource;

        public SubQuestion() {}

        public SubQuestion(String id, String question, List<String> dependsOn, String expectedSource) {
            this.id = id;
            this.question = question;
            this.dependsOn = dependsOn;
            this.expectedSource = expectedSource;
        }

        public String getId() { return id; }
        public void setId(String id) { this.id = id; }
        public String getQuestion() { return question; }
        public void setQuestion(String question) { this.question = question; }
        public List<String> getDependsOn() { return dependsOn; }
        public void setDependsOn(List<String> dependsOn) { this.dependsOn = dependsOn; }
        public String getExpectedSource() { return expectedSource; }
        public void setExpectedSource(String expectedSource) { this.expectedSource = expectedSource; }
    }
}

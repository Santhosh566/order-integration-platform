package com.example.orders.ai.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * The orders.ai.* settings in application.yml.
 *
 * @param enabled  false: the assistant's endpoints answer 503; the rest of the shop is unaffected
 * @param policies the policy question answering (RAG over src/main/resources/ai/policies)
 */
@ConfigurationProperties("orders.ai")
public record AiProperties(boolean enabled, Policies policies) {

    /**
     * @param indexOnStartup      embed changed policy files into vector_store when the application starts
     * @param topK                passages given to the model per question
     * @param similarityThreshold how close in meaning (0..1, cosine similarity) a passage must be to count
     * @param transformQuery      translate the question to English and rewrite it for search first
     * @param maxQuestionLength   longer questions are refused (400)
     * @param questionsPerHour    per user; more are refused (429)
     */
    public record Policies(boolean indexOnStartup, int topK, double similarityThreshold, boolean transformQuery,
                           int maxQuestionLength, int questionsPerHour) {}
}

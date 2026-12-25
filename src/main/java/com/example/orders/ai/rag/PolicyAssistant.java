package com.example.orders.ai.rag;

import com.example.orders.ai.config.AiProperties;
import com.example.orders.exception.AiUnavailableException;
import com.example.orders.exception.InvalidOrderException;
import com.example.orders.exception.TooManyAttemptsException;
import com.example.orders.model.Role;
import com.example.orders.security.Viewer;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.document.Document;
import org.springframework.ai.rag.advisor.RetrievalAugmentationAdvisor;
import org.springframework.ai.rag.retrieval.search.VectorStoreDocumentRetriever;
import org.springframework.ai.vectorstore.filter.Filter;
import org.springframework.ai.vectorstore.filter.FilterExpressionBuilder;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Answers a question about the shop's policies from the policy documents (the "answering" half of RAG).
 *
 * Who asks decides what may be searched: customers read customer documents, delivery partners also the
 * driver handbook, admins everything. That comes from the login token, never from the question, so a
 * customer cannot talk their way into the admin documents.
 */
@Service
public class PolicyAssistant {

    private static final Logger log = LoggerFactory.getLogger(PolicyAssistant.class);

    public static final String NO_ANSWER = "I don't have information about that in our policies. "
            + "Please contact our support team, who will be happy to help.";

    /** A policy document an answer was based on. */
    public record Source(String file, String title) {}

    /**
     * @param grounded false when no policy passage matched, and the answer is the fixed NO_ANSWER
     */
    public record PolicyAnswer(String answer, List<Source> sources, boolean grounded) {}

    private final ChatClient chatClient;
    private final AiProperties properties;

    // Questions per user in the current hour, counted from their first question in it
    private final Cache<String, AtomicInteger> questionsThisHour = Caffeine.newBuilder()
            .maximumSize(100_000)
            .expireAfterWrite(Duration.ofHours(1))
            .build();

    public PolicyAssistant(@Qualifier("policyChatClient") ChatClient chatClient, AiProperties properties) {
        this.chatClient = chatClient;
        this.properties = properties;
    }

    public PolicyAnswer ask(String question, Viewer viewer) {
        if (!properties.enabled()) {
            throw new AiUnavailableException("The assistant is switched off at the moment. Please contact support.");
        }
        String text = question == null ? "" : question.strip();
        if (text.isEmpty()) {
            throw new InvalidOrderException("Type a question");
        }
        int maxLength = properties.policies().maxQuestionLength();
        if (text.length() > maxLength) {
            throw new InvalidOrderException("A question can be at most " + maxLength + " characters");
        }
        int perHour = properties.policies().questionsPerHour();
        if (questionsThisHour.get(viewer.userId(), user -> new AtomicInteger()).incrementAndGet() > perHour) {
            throw new TooManyAttemptsException("You have asked " + perHour + " questions in the last hour. Please try again later.");
        }

        ChatClientResponse response;
        try {
            response = chatClient.prompt()
                    .user(text)
                    .advisors(advisor -> advisor.param(VectorStoreDocumentRetriever.FILTER_EXPRESSION, searchFilter(viewer)))
                    .call()
                    .chatClientResponse();
        } catch (RuntimeException e) {
            log.warn("[AI] Policy question failed for user {}: {}", viewer.userId(), e.toString());
            throw new AiUnavailableException("The assistant cannot answer right now. Please try again in a moment.", e);
        }
        List<Document> passages = passages(response.context());
        String answer = response.chatResponse() == null ? null : response.chatResponse().getResult().getOutput().getText();
        if (answer == null || answer.isBlank()) {
            throw new AiUnavailableException("The assistant gave no answer. Please try again in a moment.");
        }
        return new PolicyAnswer(answer.strip(), sources(passages), !passages.isEmpty());
    }

    /** The audiences a user may read: customer always, driver for delivery partners, everything for admins. */
    static List<Object> audiences(Viewer viewer) {
        Set<Object> audiences = new LinkedHashSet<>();
        audiences.add("customer");
        if (viewer.is(Role.DELIVERY) || viewer.isAdmin()) {
            audiences.add("driver");
        }
        if (viewer.isAdmin()) {
            audiences.add("admin");
        }
        return new ArrayList<>(audiences);
    }

    static Filter.Expression searchFilter(Viewer viewer) {
        var where = new FilterExpressionBuilder();
        return where.and(where.eq("type", PolicyIndexer.TYPE), where.in("audience", audiences(viewer))).build();
    }

    private static List<Document> passages(Map<String, Object> context) {
        if (context.get(RetrievalAugmentationAdvisor.DOCUMENT_CONTEXT) instanceof List<?> found) {
            return found.stream().filter(Document.class::isInstance).map(Document.class::cast).toList();
        }
        return List.of();
    }

    private static List<Source> sources(List<Document> passages) {
        Set<Source> sources = new LinkedHashSet<>();
        for (Document passage : passages) {
            sources.add(new Source(String.valueOf(passage.getMetadata().get("file")),
                    String.valueOf(passage.getMetadata().get("title"))));
        }
        return List.copyOf(sources);
    }
}

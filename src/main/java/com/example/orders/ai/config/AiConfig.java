package com.example.orders.ai.config;

import com.example.orders.ai.advisor.NoPolicyFoundAdvisor;
import com.example.orders.ai.rag.PolicyAssistant;
import com.example.orders.ai.rag.PolicyIndexer;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.prompt.PromptTemplate;
import org.springframework.ai.document.Document;
import org.springframework.ai.rag.advisor.RetrievalAugmentationAdvisor;
import org.springframework.ai.rag.generation.augmentation.ContextualQueryAugmenter;
import org.springframework.ai.rag.preretrieval.query.transformation.QueryTransformer;
import org.springframework.ai.rag.preretrieval.query.transformation.RewriteQueryTransformer;
import org.springframework.ai.rag.preretrieval.query.transformation.TranslationQueryTransformer;
import org.springframework.ai.rag.retrieval.search.VectorStoreDocumentRetriever;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.ai.vectorstore.filter.FilterExpressionBuilder;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.Resource;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;

/**
 * The policy assistant's ChatClient: modular RAG (docs/SPRING_AI_PLAN.txt, section 13).
 *
 * <pre>
 * question
 *   -> TranslationQueryTransformer  any language -> English (the policies are in English)
 *   -> RewriteQueryTransformer      a clear search query, without greetings and filler
 *   -> VectorStoreDocumentRetriever top K passages above the similarity threshold, filtered by
 *                                   type = policy and the asker's audience (PolicyAssistant)
 *   -> NoPolicyFoundAdvisor         nothing found: fixed reply, the model is not asked
 *   -> ContextualQueryAugmenter     passages + question in one prompt
 *   -> chat model                   the answer
 * </pre>
 * The two transformers are short model calls of their own; orders.ai.policies.transform-query turns them off.
 */
@Configuration
@EnableConfigurationProperties(AiProperties.class)
public class AiConfig {

    /** Advisors run lowest order first; the "no passage found" check must see what the retrieval found. */
    static final int RAG_ORDER = 0;

    static final String SEARCH_TARGET = "shop's policy documents about returns, refunds, payments, cash on delivery, "
            + "delivery slots, cancellations, coupons, wallet, gift cards and invoices";

    @Bean
    public ChatClient policyChatClient(ChatClient.Builder builder, VectorStore vectorStore, AiProperties properties,
                                       @Value("classpath:ai/prompts/policy-system.st") Resource system,
                                       @Value("classpath:ai/prompts/policy-context.st") Resource context,
                                       @Value("classpath:ai/prompts/translate-query.st") Resource translate,
                                       @Value("classpath:ai/prompts/rewrite-query.st") Resource rewrite) {
        List<QueryTransformer> transformers = new ArrayList<>();
        if (properties.policies().transformQuery()) {
            transformers.add(TranslationQueryTransformer.builder()
                    .chatClientBuilder(builder.clone())
                    .promptTemplate(new PromptTemplate(translate))
                    .targetLanguage("English")
                    .build());
            transformers.add(RewriteQueryTransformer.builder()
                    .chatClientBuilder(builder.clone())
                    .promptTemplate(new PromptTemplate(rewrite))
                    .targetSearchSystem(SEARCH_TARGET)
                    .build());
        }
        var where = new FilterExpressionBuilder();
        VectorStoreDocumentRetriever retriever = VectorStoreDocumentRetriever.builder()
                .vectorStore(vectorStore)
                .topK(properties.policies().topK())
                .similarityThreshold(properties.policies().similarityThreshold())
                // Each request sets its own filter with the asker's audience; this safe default is customers only
                .filterExpression(where.and(where.eq("type", PolicyIndexer.TYPE), where.eq("audience", "customer")).build())
                .build();
        RetrievalAugmentationAdvisor rag = RetrievalAugmentationAdvisor.builder()
                .queryTransformers(transformers)
                .documentRetriever(retriever)
                .queryAugmenter(ContextualQueryAugmenter.builder()
                        .promptTemplate(new PromptTemplate(context))
                        .allowEmptyContext(true)
                        .documentFormatter(AiConfig::formatPassages)
                        .build())
                .order(RAG_ORDER)
                .build();
        return builder.clone()
                .defaultSystem(system)
                .defaultAdvisors(rag, new NoPolicyFoundAdvisor(RAG_ORDER + 1, PolicyAssistant.NO_ANSWER))
                .build();
    }

    /** Each passage with where it comes from, so the model can tell sections apart. */
    static String formatPassages(List<Document> passages) {
        return passages.stream()
                .map(p -> "[" + p.getMetadata().get("title") + " / " + p.getMetadata().get("section") + "]\n" + p.getText())
                .collect(Collectors.joining("\n\n"));
    }
}

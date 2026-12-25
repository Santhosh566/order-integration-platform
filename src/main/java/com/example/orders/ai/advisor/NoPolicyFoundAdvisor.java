package com.example.orders.ai.advisor;

import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.client.advisor.api.CallAdvisor;
import org.springframework.ai.chat.client.advisor.api.CallAdvisorChain;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.rag.advisor.RetrievalAugmentationAdvisor;

import java.util.List;

/**
 * Runs right after the RetrievalAugmentationAdvisor. When it found no policy passage close enough to the
 * question, this answers with a fixed reply and stops the chain, so the model is never asked: nothing to
 * pay for, and no chance of an answer the policies do not support.
 */
public class NoPolicyFoundAdvisor implements CallAdvisor {

    private final int order;
    private final String reply;

    public NoPolicyFoundAdvisor(int order, String reply) {
        this.order = order;
        this.reply = reply;
    }

    @Override
    public ChatClientResponse adviseCall(ChatClientRequest request, CallAdvisorChain chain) {
        if (request.context().get(RetrievalAugmentationAdvisor.DOCUMENT_CONTEXT) instanceof List<?> passages
                && !passages.isEmpty()) {
            return chain.nextCall(request);
        }
        ChatResponse fixed = new ChatResponse(List.of(new Generation(new AssistantMessage(reply))));
        return ChatClientResponse.builder().chatResponse(fixed).context(request.context()).build();
    }

    @Override
    public String getName() {
        return "NoPolicyFoundAdvisor";
    }

    @Override
    public int getOrder() {
        return order;
    }
}

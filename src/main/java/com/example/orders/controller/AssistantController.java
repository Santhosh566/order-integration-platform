package com.example.orders.controller;

import com.example.orders.ai.rag.PolicyAssistant;
import com.example.orders.ai.rag.PolicyAssistant.PolicyAnswer;
import com.example.orders.ai.rag.PolicyIndexer;
import com.example.orders.security.CurrentUser;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * The AI assistant. Phase 2: questions about the shop's policies, answered from the policy documents.
 */
@RestController
public class AssistantController {

    public record Question(String question) {}

    private final PolicyAssistant assistant;
    private final PolicyIndexer indexer;
    private final CurrentUser currentUser;

    public AssistantController(PolicyAssistant assistant, PolicyIndexer indexer, CurrentUser currentUser) {
        this.assistant = assistant;
        this.indexer = indexer;
        this.currentUser = currentUser;
    }

    /** Customers, delivery partners and admins; each searches only the documents meant for them. */
    @PostMapping("/api/assistant/policy")
    public PolicyAnswer policy(@RequestBody Question question) {
        return assistant.ask(question.question(), currentUser.require());
    }

    /** Embeds changed policy documents now instead of at the next start. Admins only (/api/admin). */
    @PostMapping("/api/admin/assistant/policies/reindex")
    public PolicyIndexer.Report reindex() {
        return indexer.reindex();
    }
}

package com.example.orders;

import com.example.orders.ai.rag.PolicyAssistant;
import com.example.orders.ai.rag.PolicyIndexer;
import io.restassured.http.ContentType;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.ai.vectorstore.filter.FilterExpressionBuilder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.not;

/**
 * Phase 2, policy RAG: the policy documents embedded with the real local model (all-MiniLM-L6-v2) into
 * pgvector, searched by meaning and audience, and answered by FakeChatModel. The query transformers are
 * on, so the whole pipeline runs as in production.
 */
@TestPropertySource(properties = {
        "orders.ai.policies.transform-query=true",
        "orders.ai.policies.questions-per-hour=3"
})
class PolicyRagIT extends IntegrationTestBase {

    @Autowired
    PolicyIndexer indexer;

    @Autowired
    VectorStore vectorStore;

    @Autowired
    FakeChatModel model;

    @BeforeEach
    void policiesAreIndexed() {
        indexer.reindex();
    }

    // ---- Indexing ----

    @Test
    void indexing_embedsEveryFileOnce_andSkipsUnchangedFiles() {
        stockJdbc.update("DELETE FROM vector_store WHERE metadata ->> 'type' = 'policy'");

        PolicyIndexer.Report first = indexer.reindex();
        PolicyIndexer.Report second = indexer.reindex();

        assertThat(first.indexed()).isEqualTo(8);
        assertThat(first.passages()).isGreaterThan(8);
        assertThat(second).isEqualTo(new PolicyIndexer.Report(0, 8, 0, 0));
        assertThat(policyRows()).isEqualTo(first.passages());
        assertThat(stockJdbc.queryForObject(
                "SELECT count(*) FROM vector_store WHERE metadata ->> 'file' = 'driver-handbook.md' AND metadata ->> 'audience' <> 'driver'",
                Integer.class)).isZero();
    }

    @Test
    void aChangedFile_isEmbeddedAgainAlone() {
        int before = policyRows();
        stockJdbc.update("UPDATE vector_store SET metadata = jsonb_set(metadata, '{hash}', '\"edited\"') "
                + "WHERE metadata ->> 'file' = 'returns.md'");

        PolicyIndexer.Report report = indexer.reindex();

        assertThat(report.indexed()).isEqualTo(1);
        assertThat(report.unchanged()).isEqualTo(7);
        assertThat(policyRows()).isEqualTo(before);
        assertThat(stockJdbc.queryForObject(
                "SELECT count(*) FROM vector_store WHERE metadata ->> 'hash' = 'edited'", Integer.class)).isZero();
    }

    @Test
    void aDeletedFile_losesItsPassages() {
        vectorStore.add(List.of(new Document("An old rule nobody follows any more.",
                Map.of("type", "policy", "file", "old-rule.md", "title", "Old", "section", "Old", "audience", "customer", "hash", "x"))));

        PolicyIndexer.Report report = indexer.reindex();

        assertThat(report.removed()).isEqualTo(1);
        assertThat(stockJdbc.queryForObject(
                "SELECT count(*) FROM vector_store WHERE metadata ->> 'file' = 'old-rule.md'", Integer.class)).isZero();
    }

    // ---- Retrieval: search by meaning, not by words ----

    @Test
    void questions_findTheRightDocument_evenInOtherWords() {
        assertThat(bestCustomerMatch("Can I send back a shirt I bought last week?")).isEqualTo("returns.md");
        assertThat(bestCustomerMatch("What is the highest order value I can pay in cash when it arrives?")).isEqualTo("payments-cod.md");
        assertThat(bestCustomerMatch("I want to deliver my order to my office instead of home")).isEqualTo("cancellations-changes.md");
        assertThat(bestCustomerMatch("How do I use the gift card my friend gave me?")).isEqualTo("coupons-wallet-giftcards.md");
        // payments-cod.md has a "Prices and tax" section too and may come first; the model gets the top 4
        assertThat(customerMatches("Which tax is charged on my bill?", 4)).contains("invoices-gst.md");
    }

    // ---- Answering ----

    @Test
    void aCustomerQuestion_isAnsweredFromTheMatchingPassages() {
        int asked = model.answerRequests().size();

        ask(customer(), "How many days do I have to return an item?")
                .statusCode(200)
                .body("answer", equalTo(FakeChatModel.ANSWER))
                .body("grounded", equalTo(true))
                .body("sources.file", hasItem("returns.md"));

        List<Prompt> requests = model.answerRequests();
        assertThat(requests).hasSize(asked + 1);
        Prompt prompt = requests.getLast();
        // The model got the shop's rules, the passages (with the window from application.yml) and the question
        assertThat(prompt.getSystemMessage().getText()).contains("Answer only from the policy context");
        assertThat(prompt.getUserMessage().getText())
                .contains("The return window is 7 days")
                .contains("Question: How many days do I have to return an item?");
    }

    @Test
    void aQuestionTheDocumentsDoNotCover_getsTheFixedReply_withoutAskingTheModel() {
        int asked = model.answerRequests().size();

        ask(customer(), "What is the capital of France?")
                .statusCode(200)
                .body("answer", equalTo(PolicyAssistant.NO_ANSWER))
                .body("grounded", equalTo(false))
                .body("sources", equalTo(List.of()));

        assertThat(model.answerRequests()).hasSize(asked);
    }

    // ---- Who may read what ----

    @Test
    void customers_neverGetAdminOrDriverDocuments() {
        String deadLetters = "How do I replay a failed message from the dead letter queue?";
        String pay = "How much does a delivery partner earn for each delivery?";

        ask(customer(), deadLetters).statusCode(200).body("sources.file", not(hasItem("admin-operations.md")));
        ask(customer(), pay).statusCode(200).body("sources.file", not(hasItem("driver-handbook.md")));

        ask(asUser(TestTokens.DRIVER_ONE, "DELIVERY"), pay).statusCode(200).body("sources.file", hasItem("driver-handbook.md"));
        ask(asUser(TestTokens.DRIVER_ONE, "DELIVERY"), deadLetters).statusCode(200).body("sources.file", not(hasItem("admin-operations.md")));
        ask(given(), deadLetters).statusCode(200).body("sources.file", hasItem("admin-operations.md"));
    }

    // ---- Guards ----

    @Test
    void onlySignedInPeopleMayAsk() {
        ask(anonymous(), "Can I return an item?").statusCode(401);
        ask(asUser(TestTokens.WAREHOUSE, "SERVICE"), "Can I return an item?").statusCode(403);
    }

    @Test
    void emptyAndOverlongQuestions_areRefused() {
        ask(customer(), "   ").statusCode(400);
        ask(customer(), "a".repeat(501)).statusCode(400).body("reason", equalTo("A question can be at most 500 characters"));
    }

    @Test
    void tooManyQuestionsInAnHour_areRefused() {
        String subject = UUID.randomUUID().toString();
        for (int i = 0; i < 3; i++) {
            ask(asUser(subject, "CUSTOMER"), "Can I pay with cash on delivery?").statusCode(200);
        }
        ask(asUser(subject, "CUSTOMER"), "Can I pay with cash on delivery?")
                .statusCode(429).body("status", equalTo("TOO_MANY_ATTEMPTS"));
    }

    @Test
    void aModelFailure_isA503_notA500() {
        model.failNextAnswer();

        ask(customer(), "When will I get my refund?").statusCode(503).body("status", equalTo("AI_UNAVAILABLE"));
    }

    @Test
    void onlyAdminsMayReindex() {
        customer().post("/api/admin/assistant/policies/reindex").then().statusCode(403);
        given().post("/api/admin/assistant/policies/reindex").then().statusCode(200).body("unchanged", equalTo(8));
    }

    // ---- helpers ----

    /** A new customer for each question, so the hourly question limit of one test does not reach another. */
    private RequestSpecification customer() {
        return asUser(UUID.randomUUID().toString(), "CUSTOMER");
    }

    private static ValidatableResponse ask(RequestSpecification who, String question) {
        return who.contentType(ContentType.JSON).body(Map.of("question", question))
                .post("/api/assistant/policy").then();
    }

    private String bestCustomerMatch(String question) {
        return customerMatches(question, 1).getFirst();
    }

    /** The files of the closest customer passages, closest first, as the retriever would find them. */
    private List<String> customerMatches(String question, int topK) {
        var where = new FilterExpressionBuilder();
        List<Document> found = vectorStore.similaritySearch(SearchRequest.builder()
                .query(question)
                .topK(topK)
                .filterExpression(where.and(where.eq("type", "policy"), where.eq("audience", "customer")).build())
                .build());
        assertThat(found).as("a passage for: " + question).isNotEmpty();
        return found.stream().map(passage -> String.valueOf(passage.getMetadata().get("file"))).toList();
    }

    private int policyRows() {
        return stockJdbc.queryForObject("SELECT count(*) FROM vector_store WHERE metadata ->> 'type' = 'policy'", Integer.class);
    }
}

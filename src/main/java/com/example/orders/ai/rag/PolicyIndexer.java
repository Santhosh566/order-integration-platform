package com.example.orders.ai.rag;

import com.example.orders.ai.config.AiProperties;
import com.example.orders.ai.rag.PolicyDocumentLoader.PolicyFile;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.document.Document;
import org.springframework.ai.reader.markdown.MarkdownDocumentReader;
import org.springframework.ai.reader.markdown.config.MarkdownDocumentReaderConfig;
import org.springframework.ai.transformer.splitter.TokenTextSplitter;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.ai.vectorstore.filter.FilterExpressionBuilder;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Keeps the policy documents' passages and their embeddings in vector_store (the "indexing" half of RAG).
 *
 * Each file is split at its headings (one passage per section, longer sections split again by size),
 * each passage is turned into 384 numbers by the embedding model, and stored with metadata saying which
 * file, section and audience it belongs to. A file whose hash is already stored is skipped, so a restart
 * re-embeds nothing; a changed file (or a changed setting it quotes) replaces its passages in one
 * transaction; a deleted file's passages are removed.
 */
@Component
public class PolicyIndexer {

    private static final Logger log = LoggerFactory.getLogger(PolicyIndexer.class);

    /** metadata.type of policy passages; products will share the table with another type */
    public static final String TYPE = "policy";

    /** What a run did: files embedded again, files skipped, files whose passages were deleted, passages written. */
    public record Report(int indexed, int unchanged, int removed, int passages) {}

    private final PolicyDocumentLoader loader;
    private final VectorStore vectorStore;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;
    private final AiProperties properties;
    // Sections are short; this only splits an unusually long one (about 400 tokens per passage)
    private final TokenTextSplitter splitter = TokenTextSplitter.builder().withChunkSize(400).build();

    public PolicyIndexer(PolicyDocumentLoader loader, VectorStore vectorStore, JdbcTemplate jdbc,
                         TransactionTemplate transaction, AiProperties properties) {
        this.loader = loader;
        this.vectorStore = vectorStore;
        this.jdbc = jdbc;
        this.transaction = transaction;
        this.properties = properties;
    }

    /** In the background, so loading the embedding model and embedding does not hold up the start. */
    @EventListener(ApplicationReadyEvent.class)
    public void indexOnStart() {
        if (!properties.enabled() || !properties.policies().indexOnStartup()) {
            return;
        }
        Thread.ofVirtual().name("policy-indexer").start(() -> {
            try {
                reindex();
            } catch (RuntimeException e) {
                log.error("[AI] Indexing the policy documents failed; the assistant answers from the passages stored before", e);
            }
        });
    }

    /** Brings vector_store in line with the policy files. One run at a time. */
    public synchronized Report reindex() {
        List<PolicyFile> files = loader.load();
        Map<String, String> stored = storedHashes();
        int indexed = 0;
        int unchanged = 0;
        int passages = 0;
        for (PolicyFile file : files) {
            if (file.hash().equals(stored.get(file.file()))) {
                unchanged++;
                continue;
            }
            List<Document> chunks = passages(file);
            transaction.executeWithoutResult(status -> {
                delete(file.file());
                vectorStore.add(chunks);
            });
            indexed++;
            passages += chunks.size();
        }
        Set<String> present = new HashSet<>();
        files.forEach(file -> present.add(file.file()));
        int removed = 0;
        for (String file : stored.keySet()) {
            if (!present.contains(file)) {
                transaction.executeWithoutResult(status -> delete(file));
                removed++;
            }
        }
        Report report = new Report(indexed, unchanged, removed, passages);
        log.info("[AI] Policy documents: {} embedded again ({} passages), {} unchanged, {} removed",
                indexed, passages, unchanged, removed);
        return report;
    }

    /** One passage per section, each starting with its document and section title so it is understood on its own. */
    List<Document> passages(PolicyFile file) {
        var reader = new MarkdownDocumentReader(
                new ByteArrayResource(file.markdown().getBytes(StandardCharsets.UTF_8)),
                MarkdownDocumentReaderConfig.builder().build());
        List<Document> sections = reader.get().stream()
                .filter(section -> section.getText() != null && !section.getText().isBlank())
                .map(section -> {
                    String heading = String.valueOf(section.getMetadata().getOrDefault("title", file.title()));
                    Map<String, Object> metadata = Map.of(
                            "type", TYPE,
                            "file", file.file(),
                            "title", file.title(),
                            "section", heading,
                            "audience", file.audience(),
                            "hash", file.hash());
                    return new Document(file.title() + " - " + heading + ": " + section.getText(), metadata);
                })
                .toList();
        return splitter.apply(sections);
    }

    /** file -> hash of its stored passages; a file stored with two hashes (an interrupted run) counts as changed. */
    private Map<String, String> storedHashes() {
        Map<String, String> hashes = new HashMap<>();
        jdbc.query("""
                SELECT metadata ->> 'file' AS file, MIN(metadata ->> 'hash') AS hash, COUNT(DISTINCT metadata ->> 'hash') AS versions
                FROM vector_store WHERE metadata ->> 'type' = ? GROUP BY metadata ->> 'file'
                """, row -> {
            hashes.put(row.getString("file"), row.getInt("versions") == 1 ? row.getString("hash") : "");
        }, TYPE);
        return hashes;
    }

    private void delete(String file) {
        var where = new FilterExpressionBuilder();
        vectorStore.delete(where.and(where.eq("type", TYPE), where.eq("file", file)).build());
    }
}

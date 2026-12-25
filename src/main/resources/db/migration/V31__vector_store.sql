-- Spring AI's PgVectorStore: one row per chunk of text with its embedding (all-MiniLM-L6-v2, 384 numbers).
-- metadata says what the chunk is: {"type":"policy","file":"returns.md","audience":"customer","hash":"..."}.
-- Products (a later phase) share the table with type = 'product'.
-- Flyway owns this table: spring.ai.vectorstore.pgvector.initialize-schema is false.
CREATE TABLE vector_store (
    id        uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    content   text NOT NULL,
    metadata  jsonb NOT NULL DEFAULT '{}'::jsonb,
    embedding vector(384) NOT NULL
);

-- Nearest-neighbour search by cosine distance (the <=> operator)
CREATE INDEX vector_store_embedding_hnsw ON vector_store USING hnsw (embedding vector_cosine_ops);

-- Re-indexing finds a file's chunks by type and file
CREATE INDEX vector_store_type_file ON vector_store ((metadata ->> 'type'), (metadata ->> 'file'));

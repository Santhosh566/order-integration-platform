-- pgvector: a "vector" column type and nearest-neighbour search, used by Spring AI's PgVectorStore
-- for the policy and catalogue embeddings. The table comes in a later migration, once the embedding
-- model (and so the vector size) is chosen.
CREATE EXTENSION IF NOT EXISTS vector;

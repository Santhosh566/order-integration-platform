-- Phase 3, the support assistant (docs/SPRING_AI_PLAN.txt section 14).

-- Spring AI's JdbcChatMemoryRepository: the last messages of each conversation. The same table and
-- indexes as Spring AI's schema-postgresql.sql; Flyway owns it (spring.ai.chat.memory.repository.jdbc
-- .initialize-schema is never). conversation_id is a support_chats.chat_id (a UUID, 36 characters).
-- Text is stored after PiiMaskingAdvisor, so phone numbers and e-mail addresses never reach this table.
CREATE TABLE spring_ai_chat_memory (
    conversation_id VARCHAR(36) NOT NULL,
    content         TEXT NOT NULL,
    type            VARCHAR(10) NOT NULL CHECK (type IN ('USER', 'ASSISTANT', 'SYSTEM', 'TOOL')),
    "timestamp"     TIMESTAMP NOT NULL,
    sequence_id     BIGINT NOT NULL
);

CREATE INDEX spring_ai_chat_memory_conversation_id_timestamp_idx
    ON spring_ai_chat_memory (conversation_id, "timestamp");
CREATE INDEX spring_ai_chat_memory_conversation_id_sequence_id_idx
    ON spring_ai_chat_memory (conversation_id, sequence_id);

-- Who a conversation belongs to. The memory table only knows an id, so every request checks here that
-- the chat is the caller's: someone else's chat answers exactly like a missing one.
CREATE TABLE support_chats (
    chat_id         VARCHAR(36) PRIMARY KEY,
    customer_id     VARCHAR(255) NOT NULL,
    -- The first question, shortened, for the list of chats
    title           VARCHAR(120) NOT NULL,
    status          VARCHAR(20) NOT NULL CHECK (status IN ('OPEN', 'ESCALATED')),
    created_at      TIMESTAMP(6) NOT NULL,
    last_message_at TIMESTAMP(6) NOT NULL
);

CREATE INDEX support_chats_customer ON support_chats (customer_id, last_message_at DESC);

-- "Talk to a person": a chat handed to the support team
CREATE TABLE support_tickets (
    ticket_id     VARCHAR(40) PRIMARY KEY,
    -- Null once the customer deletes the chat; the transcript below stays
    chat_id       VARCHAR(36) REFERENCES support_chats (chat_id) ON DELETE SET NULL,
    customer_id   VARCHAR(255) NOT NULL,
    -- Order the customer asked about, when there is one
    order_id      VARCHAR(255),
    summary       TEXT NOT NULL,
    -- The conversation as it was when the ticket was opened (masked text)
    transcript    TEXT NOT NULL,
    status        VARCHAR(20) NOT NULL CHECK (status IN ('OPEN', 'ASSIGNED', 'RESOLVED')),
    assigned_to   VARCHAR(255),
    reply         TEXT,
    replied_by    VARCHAR(255),
    replied_at    TIMESTAMP(6),
    created_at    TIMESTAMP(6) NOT NULL,
    updated_at    TIMESTAMP(6) NOT NULL,
    resolved_at   TIMESTAMP(6),
    version       BIGINT NOT NULL DEFAULT 0
);

CREATE INDEX support_tickets_status ON support_tickets (status, created_at);
CREATE INDEX support_tickets_customer ON support_tickets (customer_id, created_at DESC);
-- At most one ticket a chat is waiting on
CREATE UNIQUE INDEX support_tickets_one_open_per_chat ON support_tickets (chat_id) WHERE status <> 'RESOLVED';

-- Model use per user, feature and hour: the hourly message limit and the daily token budget. In the
-- database rather than in memory, so the limits hold across pods.
CREATE TABLE ai_usage (
    user_id           VARCHAR(255) NOT NULL,
    feature           VARCHAR(20) NOT NULL CHECK (feature IN ('POLICY', 'SUPPORT')),
    hour              TIMESTAMP(0) NOT NULL,
    requests          INT NOT NULL DEFAULT 0,
    prompt_tokens     BIGINT NOT NULL DEFAULT 0,
    completion_tokens BIGINT NOT NULL DEFAULT 0,
    PRIMARY KEY (user_id, feature, hour)
);

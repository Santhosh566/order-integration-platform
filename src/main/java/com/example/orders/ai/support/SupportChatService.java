package com.example.orders.ai.support;

import com.example.orders.exception.NotFoundException;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.MessageType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

/**
 * The customers' support chats (table support_chats) and their messages (Spring AI's chat memory, keyed by chat id).
 *
 * The memory table knows only a conversation id, so this is where ownership lives: every call names the customer,
 * and someone else's chat answers exactly like a missing one (404), as orders do.
 */
@Service
public class SupportChatService {

    public enum Status { OPEN, ESCALATED }

    public record Chat(String chatId, String title, Status status, LocalDateTime createdAt, LocalDateTime lastMessageAt) {}

    /** One message as the customer sees it again: USER or ASSISTANT, the text as stored (masked). */
    public record ChatMessage(String role, String text) {}

    private final JdbcTemplate jdbc;
    private final ChatMemory memory;

    public SupportChatService(JdbcTemplate jdbc, ChatMemory memory) {
        this.jdbc = jdbc;
        this.memory = memory;
    }

    /**
     * The chat to continue, or a new one when chatId is null.
     *
     * @throws NotFoundException when chatId is not one of this customer's chats
     */
    @Transactional
    public Chat openOrContinue(String customerId, String chatId, String firstMessage) {
        if (chatId == null || chatId.isBlank()) {
            String id = UUID.randomUUID().toString();
            LocalDateTime now = LocalDateTime.now();
            jdbc.update("insert into support_chats (chat_id, customer_id, title, status, created_at, last_message_at) "
                    + "values (?, ?, ?, 'OPEN', ?, ?)", id, customerId, title(firstMessage), now, now);
            return new Chat(id, title(firstMessage), Status.OPEN, now, now);
        }
        Chat chat = require(customerId, chatId);
        jdbc.update("update support_chats set last_message_at = ? where chat_id = ?", LocalDateTime.now(), chat.chatId());
        return chat;
    }

    public Chat require(String customerId, String chatId) {
        List<Chat> found = jdbc.query("select chat_id, title, status, created_at, last_message_at from support_chats "
                + "where chat_id = ? and customer_id = ?", (rs, i) -> new Chat(rs.getString("chat_id"), rs.getString("title"),
                Status.valueOf(rs.getString("status")), rs.getObject("created_at", LocalDateTime.class),
                rs.getObject("last_message_at", LocalDateTime.class)), chatId, customerId);
        if (found.isEmpty()) {
            throw new NotFoundException("Chat not found: " + chatId);
        }
        return found.get(0);
    }

    public List<Chat> chats(String customerId) {
        return jdbc.query("select chat_id, title, status, created_at, last_message_at from support_chats "
                        + "where customer_id = ? order by last_message_at desc limit 50",
                (rs, i) -> new Chat(rs.getString("chat_id"), rs.getString("title"), Status.valueOf(rs.getString("status")),
                        rs.getObject("created_at", LocalDateTime.class), rs.getObject("last_message_at", LocalDateTime.class)),
                customerId);
    }

    /** The messages kept for the chat (the last memory-messages of them), oldest first. */
    public List<ChatMessage> messages(String customerId, String chatId) {
        require(customerId, chatId);
        return view(memory.get(chatId));
    }

    static List<ChatMessage> view(List<Message> messages) {
        return messages.stream()
                .filter(m -> m.getMessageType() == MessageType.USER || m.getMessageType() == MessageType.ASSISTANT)
                .filter(m -> m.getText() != null && !m.getText().isBlank())
                .map(m -> new ChatMessage(m.getMessageType().name(), m.getText()))
                .toList();
    }

    /** Deletes the chat and its messages; a ticket made from it keeps its own copy of the conversation. */
    @Transactional
    public void delete(String customerId, String chatId) {
        require(customerId, chatId);
        memory.clear(chatId);
        jdbc.update("delete from support_chats where chat_id = ?", chatId);
    }

    void markEscalated(String chatId) {
        jdbc.update("update support_chats set status = 'ESCALATED' where chat_id = ?", chatId);
    }

    void markOpen(String chatId) {
        jdbc.update("update support_chats set status = 'OPEN' where chat_id = ?", chatId);
    }

    private static String title(String message) {
        String text = message == null ? "" : message.strip().replaceAll("\\s+", " ");
        if (text.isEmpty()) {
            return "New chat";
        }
        return text.length() <= 80 ? text : text.substring(0, 77) + "...";
    }
}

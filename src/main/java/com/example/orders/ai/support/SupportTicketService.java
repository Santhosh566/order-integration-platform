package com.example.orders.ai.support;

import com.example.orders.exception.InvalidOrderException;
import com.example.orders.exception.InvalidOrderStateException;
import com.example.orders.exception.NotFoundException;
import com.example.orders.model.CustomerNotification;
import com.example.orders.service.CustomerNotificationService;
import com.example.orders.service.OrderEventBroadcaster;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * "Talk to a person": a support chat handed to the support team as a ticket (table support_tickets).
 *
 * The ticket keeps its own copy of the conversation (masked, as stored), so the customer may delete the chat and the
 * team still sees what was said. A chat has at most one ticket waiting; asking again returns that ticket.
 * Admins are told at once over the live stream (staff only); the customer is notified when an admin replies.
 */
@Service
public class SupportTicketService {

    private static final Logger log = LoggerFactory.getLogger(SupportTicketService.class);

    public enum Status { OPEN, ASSIGNED, RESOLVED }

    /** @param transcript only in the admin's view of one ticket; null in lists and for the customer */
    public record Ticket(String ticketId, String chatId, String customerId, String orderId, String summary,
                         String transcript, Status status, String assignedTo, String reply, String repliedBy,
                         LocalDateTime repliedAt, LocalDateTime createdAt, LocalDateTime updatedAt,
                         LocalDateTime resolvedAt, long version) {}

    public record Reply(String text) {}

    private final JdbcTemplate jdbc;
    private final SupportChatService chats;
    private final CustomerNotificationService notifications;
    private final OrderEventBroadcaster broadcaster;

    public SupportTicketService(JdbcTemplate jdbc, SupportChatService chats, CustomerNotificationService notifications,
                                OrderEventBroadcaster broadcaster) {
        this.jdbc = jdbc;
        this.chats = chats;
        this.notifications = notifications;
        this.broadcaster = broadcaster;
    }

    // ---- Customer ----

    /**
     * Opens a ticket for one of the customer's chats, or returns the one already waiting.
     *
     * @param summary what the customer needs, written by the model, or null to use the last messages
     */
    @Transactional
    public Ticket escalate(String customerId, String chatId, String orderId, String summary) {
        chats.require(customerId, chatId);
        List<Ticket> waiting = jdbc.query("select * from support_tickets where chat_id = ? and status <> 'RESOLVED'",
                ROW, chatId);
        if (!waiting.isEmpty()) {
            return withoutTranscript(waiting.get(0));
        }
        List<SupportChatService.ChatMessage> messages = chats.messages(customerId, chatId);
        if (messages.isEmpty()) {
            throw new InvalidOrderException("Write your question in the chat first, so the team knows what you need");
        }
        String transcript = messages.stream().map(m -> (m.role().equals("USER") ? "Customer: " : "Assistant: ") + m.text())
                .collect(Collectors.joining("\n\n"));
        String text = summary != null && !summary.isBlank() ? summary.strip() : fallbackSummary(messages);
        String id = "TKT-" + UUID.randomUUID();
        LocalDateTime now = LocalDateTime.now();
        jdbc.update("insert into support_tickets (ticket_id, chat_id, customer_id, order_id, summary, transcript, status, "
                + "created_at, updated_at) values (?, ?, ?, ?, ?, ?, 'OPEN', ?, ?)",
                id, chatId, customerId, blankToNull(orderId), shorten(text, 2000), transcript, now, now);
        chats.markEscalated(chatId);
        Ticket ticket = withoutTranscript(find(id));
        broadcaster.broadcast("SUPPORT_TICKET_OPENED", ticket);
        log.info("[SUPPORT] {} opened {} from chat {}", customerId, id, chatId);
        return ticket;
    }

    public List<Ticket> customerTickets(String customerId) {
        return jdbc.query("select * from support_tickets where customer_id = ? order by created_at desc limit 50", ROW, customerId)
                .stream().map(SupportTicketService::withoutTranscript).toList();
    }

    // ---- Admin ----

    public List<Ticket> tickets(Status status) {
        List<Ticket> found = status == null
                ? jdbc.query("select * from support_tickets order by (status = 'RESOLVED'), created_at limit 200", ROW)
                : jdbc.query("select * from support_tickets where status = ? order by created_at limit 200", ROW, status.name());
        return found.stream().map(SupportTicketService::withoutTranscript).toList();
    }

    public Ticket ticket(String ticketId) {
        return find(ticketId);
    }

    /** The admin takes the ticket. */
    @Transactional
    public Ticket assign(String ticketId, String admin, Long expectedVersion) {
        Ticket t = lock(ticketId, expectedVersion);
        requireNotResolved(t);
        jdbc.update("update support_tickets set status = 'ASSIGNED', assigned_to = ?, updated_at = ?, version = version + 1 "
                + "where ticket_id = ?", admin, LocalDateTime.now(), ticketId);
        broadcaster.broadcast("SUPPORT_TICKET_UPDATED", withoutTranscript(find(ticketId)));
        return find(ticketId);
    }

    /** The admin answers; the customer sees it with the ticket and is notified. */
    @Transactional
    public Ticket reply(String ticketId, String admin, Reply reply, Long expectedVersion) {
        String text = reply == null || reply.text() == null ? "" : reply.text().strip();
        if (text.isEmpty() || text.length() > 4000) {
            throw new InvalidOrderException("A reply needs between 1 and 4000 characters");
        }
        Ticket t = lock(ticketId, expectedVersion);
        requireNotResolved(t);
        LocalDateTime now = LocalDateTime.now();
        jdbc.update("update support_tickets set status = 'ASSIGNED', assigned_to = coalesce(assigned_to, ?), reply = ?, "
                + "replied_by = ?, replied_at = ?, updated_at = ?, version = version + 1 where ticket_id = ?",
                admin, text, admin, now, now, ticketId);
        // customer_notifications.order_id holds the reference the message is about: here the ticket
        notifications.queue(new CustomerNotification(ticketId, t.customerId(), "Our support team replied to your request",
                text + "\n\nYou can also read it under My requests in the app."));
        broadcaster.broadcast("SUPPORT_TICKET_UPDATED", withoutTranscript(find(ticketId)));
        return find(ticketId);
    }

    @Transactional
    public Ticket resolve(String ticketId, String admin, Long expectedVersion) {
        Ticket t = lock(ticketId, expectedVersion);
        if (t.status() == Status.RESOLVED) {
            return t;
        }
        LocalDateTime now = LocalDateTime.now();
        jdbc.update("update support_tickets set status = 'RESOLVED', assigned_to = coalesce(assigned_to, ?), resolved_at = ?, "
                + "updated_at = ?, version = version + 1 where ticket_id = ?", admin, now, now, ticketId);
        if (t.chatId() != null) {
            chats.markOpen(t.chatId());
        }
        broadcaster.broadcast("SUPPORT_TICKET_UPDATED", withoutTranscript(find(ticketId)));
        log.info("[SUPPORT] {} resolved {}", admin, ticketId);
        return find(ticketId);
    }

    // ---- helpers ----

    private Ticket find(String ticketId) {
        List<Ticket> found = jdbc.query("select * from support_tickets where ticket_id = ?", ROW, ticketId);
        if (found.isEmpty()) {
            throw new NotFoundException("Ticket not found: " + ticketId);
        }
        return found.get(0);
    }

    /** Locks the row; with If-Match, refuses a ticket that changed since the admin opened it. */
    private Ticket lock(String ticketId, Long expectedVersion) {
        List<Ticket> found = jdbc.query("select * from support_tickets where ticket_id = ? for update", ROW, ticketId);
        if (found.isEmpty()) {
            throw new NotFoundException("Ticket not found: " + ticketId);
        }
        Ticket t = found.get(0);
        if (expectedVersion != null && expectedVersion != t.version()) {
            throw new InvalidOrderStateException("Ticket " + ticketId + " was changed by someone else. Reload it and try again.");
        }
        return t;
    }

    private static void requireNotResolved(Ticket t) {
        if (t.status() == Status.RESOLVED) {
            throw new InvalidOrderStateException("Ticket " + t.ticketId() + " is already resolved");
        }
    }

    private static String fallbackSummary(List<SupportChatService.ChatMessage> messages) {
        List<String> asked = messages.stream().filter(m -> m.role().equals("USER")).map(SupportChatService.ChatMessage::text).toList();
        List<String> last = asked.subList(Math.max(0, asked.size() - 3), asked.size());
        return "The customer asked: " + String.join(" / ", last);
    }

    private static Ticket withoutTranscript(Ticket t) {
        return new Ticket(t.ticketId(), t.chatId(), t.customerId(), t.orderId(), t.summary(), null, t.status(), t.assignedTo(),
                t.reply(), t.repliedBy(), t.repliedAt(), t.createdAt(), t.updatedAt(), t.resolvedAt(), t.version());
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.strip();
    }

    private static String shorten(String text, int max) {
        return text.length() <= max ? text : text.substring(0, max - 3) + "...";
    }

    private static final RowMapper<Ticket> ROW = (rs, i) -> new Ticket(rs.getString("ticket_id"), rs.getString("chat_id"),
            rs.getString("customer_id"), rs.getString("order_id"), rs.getString("summary"), rs.getString("transcript"),
            Status.valueOf(rs.getString("status")), rs.getString("assigned_to"), rs.getString("reply"),
            rs.getString("replied_by"), rs.getObject("replied_at", LocalDateTime.class),
            rs.getObject("created_at", LocalDateTime.class), rs.getObject("updated_at", LocalDateTime.class),
            rs.getObject("resolved_at", LocalDateTime.class), rs.getLong("version"));
}

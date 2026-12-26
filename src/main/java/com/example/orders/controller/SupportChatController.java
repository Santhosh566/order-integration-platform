package com.example.orders.controller;

import com.example.orders.ai.support.SupportAssistant;
import com.example.orders.ai.support.SupportAssistant.ChatEvent;
import com.example.orders.ai.support.SupportChatService;
import com.example.orders.ai.support.SupportTicketService;
import com.example.orders.security.CurrentUser;
import com.example.orders.security.Viewer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.scheduler.Schedulers;

import java.io.IOException;
import java.util.List;
import java.util.Map;

/**
 * The customers' support chat (Phase 3). Customers only (SecurityConfig); each one sees only their own chats.
 *
 * POST /api/stream/assistant/chat streams the answer as server-sent events, read by the web app with fetch()
 * (EventSource cannot POST or send the Authorization header):
 * <pre>
 * event: started   {"chatId": "..."}
 * event: token     {"text": "Your order "}          many
 * event: proposal  {...Proposal...}                 zero or more: show a Confirm button
 * event: done      {"chatId": "...", "blocked": false}
 * event: error     {"chatId": "...", "message": "..."}   instead of done when the model fails
 * </pre>
 * Under /api/stream/ so nginx passes the events through at once (proxy_buffering off).
 */
@RestController
public class SupportChatController {

    private static final Logger log = LoggerFactory.getLogger(SupportChatController.class);

    public record Escalation(String orderId) {}

    private final SupportAssistant assistant;
    private final SupportChatService chats;
    private final SupportTicketService tickets;
    private final CurrentUser currentUser;

    public SupportChatController(SupportAssistant assistant, SupportChatService chats, SupportTicketService tickets,
                                 CurrentUser currentUser) {
        this.assistant = assistant;
        this.chats = chats;
        this.tickets = tickets;
        this.currentUser = currentUser;
    }

    /** {"chatId": null for a new chat, "message": "..."} -> the whole answer */
    @PostMapping("/api/assistant/chat")
    public SupportAssistant.ChatReply chat(@RequestBody SupportAssistant.Message message) {
        return assistant.chat(message, currentUser.require(), authentication());
    }

    /**
     * The same, streamed. A refused message (400, 404, 429, 503) is a plain JSON error reply, before any event, so
     * clients send "Accept: text/event-stream, application/json". (No produces = text/event-stream here: it would
     * stop the error reply from being written as JSON.)
     */
    @PostMapping("/api/stream/assistant/chat")
    public SseEmitter stream(@RequestBody SupportAssistant.Message message) {
        Flux<ChatEvent> events = assistant.stream(message, currentUser.require(), authentication());
        SseEmitter emitter = new SseEmitter(120_000L);
        Disposable subscription = events
                .subscribeOn(Schedulers.boundedElastic())
                .subscribe(event -> send(emitter, event), error -> emitter.completeWithError(error), emitter::complete);
        // The customer closed the chat or lost the connection: stop asking the model
        emitter.onCompletion(subscription::dispose);
        emitter.onTimeout(subscription::dispose);
        emitter.onError(e -> subscription.dispose());
        return emitter;
    }

    @GetMapping("/api/assistant/chats")
    public List<SupportChatService.Chat> chats() {
        return chats.chats(currentUser.require().userId());
    }

    @GetMapping("/api/assistant/chats/{chatId}/messages")
    public List<SupportChatService.ChatMessage> messages(@PathVariable String chatId) {
        return chats.messages(currentUser.require().userId(), chatId);
    }

    @DeleteMapping("/api/assistant/chats/{chatId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void delete(@PathVariable String chatId) {
        chats.delete(currentUser.require().userId(), chatId);
    }

    /** "Talk to a person". {"orderId": optional} */
    @PostMapping("/api/assistant/chats/{chatId}/escalate")
    @ResponseStatus(HttpStatus.CREATED)
    public SupportTicketService.Ticket escalate(@PathVariable String chatId, @RequestBody(required = false) Escalation body) {
        Viewer viewer = currentUser.require();
        return assistant.escalate(chatId, body == null ? null : body.orderId(), viewer);
    }

    /** The customer's requests to the support team, with the team's replies. */
    @GetMapping("/api/assistant/tickets")
    public List<SupportTicketService.Ticket> tickets() {
        return tickets.customerTickets(currentUser.require().userId());
    }

    // ---- helpers ----

    private static Authentication authentication() {
        return SecurityContextHolder.getContext().getAuthentication();
    }

    private static void send(SseEmitter emitter, ChatEvent event) {
        String name;
        Object data;
        switch (event) {
            case ChatEvent.Started s -> { name = "started"; data = Map.of("chatId", s.chatId()); }
            case ChatEvent.Token t -> { name = "token"; data = Map.of("text", t.text()); }
            case ChatEvent.ProposalMade p -> { name = "proposal"; data = p.proposal(); }
            case ChatEvent.Done d -> { name = "done"; data = Map.of("chatId", d.chatId(), "blocked", d.blocked()); }
            case ChatEvent.Failed f -> { name = "error"; data = Map.of("chatId", f.chatId(), "message", f.message()); }
        }
        try {
            emitter.send(SseEmitter.event().name(name).data(data, MediaType.APPLICATION_JSON));
        } catch (IOException | IllegalStateException e) {
            // The browser went away; onCompletion/onError disposes the subscription
            log.debug("[AI] Support stream closed by the client: {}", e.toString());
        }
    }
}

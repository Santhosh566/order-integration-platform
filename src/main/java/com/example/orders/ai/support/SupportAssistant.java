package com.example.orders.ai.support;

import com.example.orders.ai.advisor.PiiMaskingAdvisor;
import com.example.orders.ai.advisor.SensitiveInputAdvisor;
import com.example.orders.ai.config.AiProperties;
import com.example.orders.ai.tools.Proposal;
import com.example.orders.ai.tools.ToolCallScope;
import com.example.orders.ai.usage.AiUsageService;
import com.example.orders.exception.AiUnavailableException;
import com.example.orders.exception.InvalidOrderException;
import com.example.orders.model.Role;
import com.example.orders.security.Viewer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.metadata.Usage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.Resource;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;

import java.time.Duration;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;

/**
 * The customers' support chat: one message in, an answer out (whole, or streamed piece by piece), with the
 * proposals the tools made on the way. See SupportChatConfig for the advisors and CustomerTools for the tools.
 *
 * Before the model: AI switched on, the message's length, the hourly limit and the daily token budget
 * (ai_usage, shared by all pods), and that the chat is the caller's. After: the tokens used are recorded.
 */
@Service
public class SupportAssistant {

    private static final Logger log = LoggerFactory.getLogger(SupportAssistant.class);
    private static final DateTimeFormatter TODAY = DateTimeFormatter.ofPattern("EEEE d MMMM yyyy");
    private static final Duration STREAM_TIMEOUT = Duration.ofSeconds(90);

    public static final String UNAVAILABLE = "The assistant cannot answer right now. Please try again in a moment, "
            + "or press \"Talk to a person\".";

    /** @param blocked the message carried a secret or tried to change the assistant's rules; it was not kept */
    public record ChatReply(String chatId, String reply, List<Proposal> proposals, boolean blocked) {}

    /** One event of a streamed answer. */
    public sealed interface ChatEvent {
        record Started(String chatId) implements ChatEvent {}
        record Token(String text) implements ChatEvent {}
        record ProposalMade(Proposal proposal) implements ChatEvent {}
        record Done(String chatId, boolean blocked) implements ChatEvent {}
        record Failed(String chatId, String message) implements ChatEvent {}
    }

    public record Message(String chatId, String message) {}

    private final ChatClient chatClient;
    private final ChatClient summaryClient;
    private final SupportChatService chats;
    private final SupportTicketService tickets;
    private final AiUsageService usage;
    private final AiProperties properties;
    private final Resource system;
    private final Resource summaryPrompt;

    public SupportAssistant(@Qualifier("supportChatClient") ChatClient chatClient,
                            @Qualifier("supportSummaryClient") ChatClient summaryClient,
                            SupportChatService chats, SupportTicketService tickets, AiUsageService usage,
                            AiProperties properties,
                            @Value("classpath:ai/prompts/support-system.st") Resource system,
                            @Value("classpath:ai/prompts/support-summary.st") Resource summaryPrompt) {
        this.chatClient = chatClient;
        this.summaryClient = summaryClient;
        this.chats = chats;
        this.tickets = tickets;
        this.usage = usage;
        this.properties = properties;
        this.system = system;
        this.summaryPrompt = summaryPrompt;
    }

    /** The whole answer at once (Postman, tests, clients that cannot read a stream). */
    public ChatReply chat(Message message, Viewer viewer, Authentication authentication) {
        Prepared p = prepare(message, viewer, authentication);
        ChatClientResponse response;
        try {
            response = request(p).call().chatClientResponse();
        } catch (RuntimeException e) {
            log.warn("[AI] Support message failed for user {} in chat {}: {}", viewer.userId(), p.chatId(), e.toString());
            throw new AiUnavailableException(UNAVAILABLE, e);
        }
        ChatResponse chat = response.chatResponse();
        record(viewer, chat == null ? null : chat.getMetadata().getUsage());
        String text = chat == null || chat.getResult() == null ? null : chat.getResult().getOutput().getText();
        if (text == null || text.isBlank()) {
            throw new AiUnavailableException(UNAVAILABLE);
        }
        return new ChatReply(p.chatId(), text.strip(), List.copyOf(p.scope().proposals()),
                Boolean.TRUE.equals(response.context().get(SensitiveInputAdvisor.BLOCKED)));
    }

    /**
     * The answer as it is written: Started, then Tokens, then any ProposalMade, then Done; Failed instead of Done
     * when the model fails (the stream never errors, so the web app always gets a last event).
     * The limits are checked before the stream starts: a refusal is a normal HTTP error (400, 404, 429, 503).
     */
    public Flux<ChatEvent> stream(Message message, Viewer viewer, Authentication authentication) {
        Prepared p = prepare(message, viewer, authentication);
        AtomicReference<Usage> lastUsage = new AtomicReference<>();
        AtomicReference<Boolean> blocked = new AtomicReference<>(false);
        Flux<ChatEvent> tokens = request(p).stream().chatClientResponse()
                .timeout(STREAM_TIMEOUT)
                .concatMap(r -> {
                    if (Boolean.TRUE.equals(r.context().get(SensitiveInputAdvisor.BLOCKED))) {
                        blocked.set(true);
                    }
                    ChatResponse chat = r.chatResponse();
                    if (chat == null) {
                        return Flux.empty();
                    }
                    Usage u = chat.getMetadata().getUsage();
                    if (u != null && u.getTotalTokens() != null && u.getTotalTokens() > 0) {
                        lastUsage.set(u);
                    }
                    String text = chat.getResult() == null ? null : chat.getResult().getOutput().getText();
                    return text == null || text.isEmpty() ? Flux.empty() : Flux.just((ChatEvent) new ChatEvent.Token(text));
                });
        Flux<ChatEvent> ending = Flux.defer(() -> {
            record(viewer, lastUsage.get());
            Flux<ChatEvent> proposals = Flux.fromIterable(p.scope().proposals()).map(ChatEvent.ProposalMade::new);
            return proposals.concatWith(Flux.just(new ChatEvent.Done(p.chatId(), blocked.get())));
        });
        return Flux.<ChatEvent>just(new ChatEvent.Started(p.chatId()))
                .concatWith(tokens)
                .concatWith(ending)
                .onErrorResume(e -> {
                    log.warn("[AI] Support stream failed for user {} in chat {}: {}", viewer.userId(), p.chatId(), e.toString());
                    record(viewer, lastUsage.get());
                    return Flux.just(new ChatEvent.Failed(p.chatId(), UNAVAILABLE));
                });
    }

    /** "Talk to a person": a ticket with a short summary written by the model, or the last questions if it is down. */
    public SupportTicketService.Ticket escalate(String chatId, String orderId, Viewer viewer) {
        requireCustomer(viewer);
        String transcript = chats.messages(viewer.userId(), chatId).stream()
                .map(m -> (m.role().equals("USER") ? "Customer: " : "Assistant: ") + m.text())
                .collect(Collectors.joining("\n"));
        String summary = null;
        if (properties.enabled() && !transcript.isBlank()) {
            try {
                ChatResponse response = summaryClient.prompt()
                        .user(u -> u.text(summaryPrompt).param("transcript", transcript))
                        .call().chatResponse();
                if (response != null && response.getResult() != null) {
                    summary = response.getResult().getOutput().getText();
                    record(viewer, response.getMetadata().getUsage());
                }
            } catch (RuntimeException e) {
                log.warn("[AI] Ticket summary failed for chat {}; using the last questions: {}", chatId, e.toString());
            }
        }
        return tickets.escalate(viewer.userId(), chatId, orderId, summary);
    }

    // ---- helpers ----

    private record Prepared(String chatId, String text, ToolCallScope scope) {}

    private Prepared prepare(Message message, Viewer viewer, Authentication authentication) {
        if (!properties.enabled()) {
            throw new AiUnavailableException("The assistant is switched off at the moment. Please contact support.");
        }
        requireCustomer(viewer);
        String text = message == null || message.message() == null ? "" : message.message().strip();
        if (text.isEmpty()) {
            throw new InvalidOrderException("Type a message");
        }
        AiProperties.Support s = properties.support();
        if (text.length() > s.maxMessageLength()) {
            throw new InvalidOrderException("A message can be at most " + s.maxMessageLength() + " characters");
        }
        // The title is stored, so it is masked, and a message with a secret gives none
        String title = SensitiveInputAdvisor.refusalFor(text) == null ? PiiMaskingAdvisor.mask(text) : null;
        String chatId = message.chatId() == null || message.chatId().isBlank() ? null : message.chatId().strip();
        if (chatId != null) {
            chats.require(viewer.userId(), chatId);
        }
        usage.admit(viewer.userId(), AiUsageService.Feature.SUPPORT, s.messagesPerHour(), s.tokensPerDay());
        SupportChatService.Chat chat = chats.openOrContinue(viewer.userId(), chatId, title);
        return new Prepared(chat.chatId(), text, ToolCallScope.of(authentication));
    }

    private ChatClient.ChatClientRequestSpec request(Prepared p) {
        return chatClient.prompt()
                .system(sp -> sp.text(system).param("today", LocalDate.now().format(TODAY)))
                .user(p.text())
                .advisors(a -> a.param(ChatMemory.CONVERSATION_ID, p.chatId()))
                .toolContext(p.scope().asToolContext());
    }

    private void record(Viewer viewer, Usage used) {
        try {
            usage.record(viewer.userId(), AiUsageService.Feature.SUPPORT, used);
        } catch (RuntimeException e) {
            log.warn("[AI] Could not record token use for {}: {}", viewer.userId(), e.toString());
        }
    }

    private static void requireCustomer(Viewer viewer) {
        if (!viewer.is(Role.CUSTOMER)) {
            throw new AccessDeniedException("The support chat is for customers");
        }
    }
}

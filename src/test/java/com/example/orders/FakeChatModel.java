package com.example.orders;

import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.metadata.DefaultUsage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.DefaultToolCallingChatOptions;
import reactor.core.publisher.Flux;

import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Stands in for the chat model (Groq) in tests, so no test calls a paid API or needs a key.
 *
 * Policy assistant (Phase 2): the query transformers' prompts (translate-query.st, rewrite-query.st) are answered
 * with the question unchanged, as a model would for an English question. Every other prompt is an answer request:
 * it is recorded and answered with ANSWER.
 *
 * Support assistant (Phase 3): a test scripts what the model does next, as a real model would decide it:
 * {@code script(callTool("getOrderDetails", "{\"orderId\":\"ORD-1\"}"), answer("It is on its way"))}.
 * Each model call takes the next step; with no step left the answer is SUPPORT_ANSWER. Tool calls are executed for
 * real by Spring AI's ToolCallingAdvisor, and their results are recorded (toolResults). Streaming splits the answer
 * into a few pieces. Every call reports 10 + 5 tokens of usage.
 */
public class FakeChatModel implements ChatModel {

    public static final String ANSWER = "Fake answer from the policy passages.";
    public static final String SUPPORT_ANSWER = "Fake support answer.";
    public static final String SUMMARY = "The customer needs help with an order (fake summary).";

    /** One thing the model does: call a tool, or answer. */
    public record Step(String toolName, String arguments, String answer) {}

    public static Step callTool(String name, String argumentsJson) {
        return new Step(name, argumentsJson, null);
    }

    public static Step answer(String text) {
        return new Step(null, null, text);
    }

    private final List<Prompt> answerRequests = new CopyOnWriteArrayList<>();
    private final List<Prompt> supportRequests = new CopyOnWriteArrayList<>();
    private final List<ToolResponseMessage.ToolResponse> toolResults = new CopyOnWriteArrayList<>();
    private final Queue<Step> script = new ConcurrentLinkedQueue<>();
    private final AtomicBoolean failNext = new AtomicBoolean();

    /** Tool calling needs ToolCallingChatOptions, as OpenAiChatModel's options are. */
    @Override
    public ChatOptions getOptions() {
        return DefaultToolCallingChatOptions.builder().build();
    }

    @Override
    public ChatResponse call(Prompt prompt) {
        String user = prompt.getUserMessage().getText();
        if (user.contains("TASK: TRANSLATE_QUERY") || user.contains("TASK: REWRITE_QUERY")) {
            return reply(new AssistantMessage(questionIn(user)));
        }
        if (user.contains("TASK: SUMMARIZE_FOR_SUPPORT")) {
            return reply(new AssistantMessage(SUMMARY));
        }
        if (isSupport(prompt)) {
            return support(prompt);
        }
        answerRequests.add(prompt);
        failIfAsked();
        return reply(new AssistantMessage(ANSWER));
    }

    @Override
    public Flux<ChatResponse> stream(Prompt prompt) {
        ChatResponse whole;
        try {
            whole = call(prompt);
        } catch (RuntimeException e) {
            return Flux.error(e);
        }
        AssistantMessage message = whole.getResult().getOutput();
        if (message.hasToolCalls()) {
            return Flux.just(whole);
        }
        // A few pieces, as a model streams them; usage on the last one, as OpenAI sends it
        String text = message.getText() == null ? "" : message.getText();
        List<ChatResponse> pieces = new ArrayList<>();
        int size = Math.max(1, text.length() / 3);
        for (int i = 0; i < text.length(); i += size) {
            boolean last = i + size >= text.length();
            String piece = text.substring(i, Math.min(text.length(), i + size));
            pieces.add(last ? reply(new AssistantMessage(piece))
                    : new ChatResponse(List.of(new Generation(new AssistantMessage(piece)))));
        }
        return Flux.fromIterable(pieces);
    }

    // ---- Support ----

    private ChatResponse support(Prompt prompt) {
        supportRequests.add(prompt);
        Message last = prompt.getInstructions().get(prompt.getInstructions().size() - 1);
        if (last instanceof ToolResponseMessage results) {
            toolResults.addAll(results.getResponses());
        }
        failIfAsked();
        Step step = script.poll();
        if (step == null) {
            return reply(new AssistantMessage(SUPPORT_ANSWER));
        }
        if (step.toolName() != null) {
            return reply(AssistantMessage.builder().content("")
                    .toolCalls(List.of(new AssistantMessage.ToolCall("call-" + UUID.randomUUID(), "function",
                            step.toolName(), step.arguments())))
                    .build());
        }
        return reply(new AssistantMessage(step.answer()));
    }

    private static boolean isSupport(Prompt prompt) {
        return prompt.getSystemMessage() != null && prompt.getSystemMessage().getText() != null
                && prompt.getSystemMessage().getText().contains("customer support assistant");
    }

    /** What the model does at its next calls, in order. Replaces any steps left from before. */
    public void script(Step... steps) {
        script.clear();
        script.addAll(List.of(steps));
    }

    /** The support prompts the model received, oldest first (each tool round is one). */
    public List<Prompt> supportRequests() {
        return List.copyOf(supportRequests);
    }

    /** What the tools returned to the model, oldest first. */
    public List<ToolResponseMessage.ToolResponse> toolResults() {
        return List.copyOf(toolResults);
    }

    /** Forgets what was recorded and scripted, between tests. */
    public void reset() {
        answerRequests.clear();
        supportRequests.clear();
        toolResults.clear();
        script.clear();
        failNext.set(false);
    }

    // ---- Policy ----

    /** The answer requests the model received, oldest first. */
    public List<Prompt> answerRequests() {
        return List.copyOf(answerRequests);
    }

    /** The next answer request fails, as when the model cannot be reached. */
    public void failNextAnswer() {
        failNext.set(true);
    }

    private void failIfAsked() {
        if (failNext.getAndSet(false)) {
            throw new IllegalStateException("Model unreachable (simulated)");
        }
    }

    private static ChatResponse reply(AssistantMessage message) {
        return ChatResponse.builder()
                .generations(List.of(new Generation(message)))
                .metadata(ChatResponseMetadata.builder().usage(new DefaultUsage(10, 5)).build())
                .build();
    }

    private static String questionIn(String prompt) {
        int start = prompt.indexOf("Question: ") + "Question: ".length();
        int end = prompt.indexOf('\n', start);
        return prompt.substring(start, end < 0 ? prompt.length() : end).strip();
    }
}

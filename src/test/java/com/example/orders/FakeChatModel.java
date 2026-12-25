package com.example.orders;

import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Stands in for the chat model (Groq) in tests, so no test calls a paid API or needs a key.
 *
 * The query transformers' prompts (ai/prompts/translate-query.st, rewrite-query.st) are answered with the
 * question unchanged, as a model would for an English question. Every other prompt is an answer request:
 * it is recorded, so a test can see what the model was given, and answered with ANSWER.
 */
public class FakeChatModel implements ChatModel {

    public static final String ANSWER = "Fake answer from the policy passages.";

    private final List<Prompt> answerRequests = new CopyOnWriteArrayList<>();
    private final AtomicBoolean failNext = new AtomicBoolean();

    @Override
    public ChatResponse call(Prompt prompt) {
        String user = prompt.getUserMessage().getText();
        String reply;
        if (user.contains("TASK: TRANSLATE_QUERY") || user.contains("TASK: REWRITE_QUERY")) {
            reply = questionIn(user);
        } else {
            answerRequests.add(prompt);
            if (failNext.getAndSet(false)) {
                throw new IllegalStateException("Model unreachable (simulated)");
            }
            reply = ANSWER;
        }
        return new ChatResponse(List.of(new Generation(new AssistantMessage(reply))));
    }

    /** The answer requests the model received, oldest first. */
    public List<Prompt> answerRequests() {
        return List.copyOf(answerRequests);
    }

    /** The next answer request fails, as when the model cannot be reached. */
    public void failNextAnswer() {
        failNext.set(true);
    }

    private static String questionIn(String prompt) {
        int start = prompt.indexOf("Question: ") + "Question: ".length();
        int end = prompt.indexOf('\n', start);
        return prompt.substring(start, end < 0 ? prompt.length() : end).strip();
    }
}

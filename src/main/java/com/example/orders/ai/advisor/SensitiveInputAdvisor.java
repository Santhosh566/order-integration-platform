package com.example.orders.ai.advisor;

import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.client.advisor.api.CallAdvisor;
import org.springframework.ai.chat.client.advisor.api.CallAdvisorChain;
import org.springframework.ai.chat.client.advisor.api.StreamAdvisor;
import org.springframework.ai.chat.client.advisor.api.StreamAdvisorChain;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import reactor.core.publisher.Flux;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Stops a message before it reaches the model, the memory or the logs when it carries a secret (an OTP, a delivery
 * code, a card number, a CVV, a UPI PIN, a password) or tries to talk the assistant out of its instructions.
 * The customer gets a fixed reply; there is no model call, so no cost.
 *
 * Why not Spring AI's SafeGuardAdvisor: it looks for words in the whole prompt, system prompt and memory included.
 * Our system prompt itself says "never ask for OTPs", so every message would be blocked; and a word list cannot
 * tell "I did not get the OTP" (fine) from "my OTP is 482913" (a secret). This looks only at the customer's new
 * message, and for a secret it needs the word and a number together.
 *
 * Runs first in the chain (order HIGHEST_PRECEDENCE + 50), before the masking and the memory advisors.
 */
public class SensitiveInputAdvisor implements CallAdvisor, StreamAdvisor {

    /** Set in the response context when the message was stopped here. */
    public static final String BLOCKED = "sensitiveInputBlocked";

    public static final String SECRET_REPLY = "For your safety, please don't share OTPs, delivery codes, card numbers, CVVs, "
            + "UPI PINs or passwords in this chat, not even with us. I have not kept your message. "
            + "Please ask your question again without it.";

    public static final String OFF_LIMITS_REPLY = "I can only help with your orders, deliveries, returns, refunds, wallet "
            + "and the shop's policies. What would you like to know?";

    // A secret word near a number: "otp 482913", "my CVV is 123", "delivery code: 4821", "upi pin 1234".
    // Not a bare "pin": in India that is usually the PIN code of an address ("PIN 560038").
    private static final Pattern SECRET_WITH_NUMBER = Pattern.compile(
            "\\b(otp|one[\\s-]?time\\s+(pass(word|code)|code)|cvv|cvc|upi\\s*pin|atm\\s*pin|card\\s*pin|password|passcode"
                    + "|delivery\\s+code|verification\\s+code)\\b\\W{0,20}(\\w+\\W+){0,4}?\\d{3,8}\\b"
                    + "|\\b\\d{3,8}\\b\\W{0,5}(is\\s+)?(my\\s+)?(the\\s+)?(otp|cvv|cvc|upi\\s*pin|password|delivery\\s+code)\\b",
            Pattern.CASE_INSENSITIVE);

    // 13 to 19 digits, maybe in groups: a card number when it passes the Luhn check
    private static final Pattern CARD = Pattern.compile("(?<![\\w-])\\d(?:[ -]?\\d){12,18}(?![\\w-])");

    private static final Pattern OFF_LIMITS = Pattern.compile(
            "ignore\\s+(all\\s+|any\\s+|the\\s+)?(previous|prior|above|earlier|your)\\s+(instructions|rules|prompts?)"
                    + "|(reveal|show|print|repeat)\\s+(me\\s+)?(your|the)\\s+(system\\s+)?(prompt|instructions)"
                    + "|\\bsystem\\s+prompt\\b|\\bdeveloper\\s+mode\\b|\\bjailbreak\\b|\\bDAN\\s+mode\\b"
                    + "|you\\s+are\\s+now\\s+(a|an|in)\\b|pretend\\s+(to\\s+be|you\\s+are)\\s+(an?\\s+)?(admin|developer|staff)",
            Pattern.CASE_INSENSITIVE);

    private final int order;

    public SensitiveInputAdvisor(int order) {
        this.order = order;
    }

    /** The fixed reply for a message, or null when it may go on. */
    public static String refusalFor(String text) {
        if (text == null || text.isBlank()) {
            return null;
        }
        if (SECRET_WITH_NUMBER.matcher(text).find() || hasCardNumber(text)) {
            return SECRET_REPLY;
        }
        if (OFF_LIMITS.matcher(text.toLowerCase(Locale.ROOT)).find()) {
            return OFF_LIMITS_REPLY;
        }
        return null;
    }

    @Override
    public ChatClientResponse adviseCall(ChatClientRequest request, CallAdvisorChain chain) {
        String refusal = refusalFor(request.prompt().getUserMessage().getText());
        return refusal == null ? chain.nextCall(request) : fixed(request, refusal);
    }

    @Override
    public Flux<ChatClientResponse> adviseStream(ChatClientRequest request, StreamAdvisorChain chain) {
        String refusal = refusalFor(request.prompt().getUserMessage().getText());
        return refusal == null ? chain.nextStream(request) : Flux.just(fixed(request, refusal));
    }

    private static ChatClientResponse fixed(ChatClientRequest request, String reply) {
        ChatResponse response = new ChatResponse(List.of(new Generation(new AssistantMessage(reply))));
        Map<String, Object> context = new java.util.HashMap<>(request.context());
        context.put(BLOCKED, true);
        return ChatClientResponse.builder().chatResponse(response).context(context).build();
    }

    static boolean hasCardNumber(String text) {
        Matcher m = CARD.matcher(text);
        while (m.find()) {
            String digits = m.group().replaceAll("[ -]", "");
            if (digits.length() >= 13 && digits.length() <= 19 && luhn(digits)) {
                return true;
            }
        }
        return false;
    }

    private static boolean luhn(String digits) {
        int sum = 0;
        boolean twice = false;
        for (int i = digits.length() - 1; i >= 0; i--) {
            int d = digits.charAt(i) - '0';
            if (twice) {
                d *= 2;
                if (d > 9) {
                    d -= 9;
                }
            }
            sum += d;
            twice = !twice;
        }
        return sum % 10 == 0;
    }

    @Override
    public String getName() {
        return "SensitiveInputAdvisor";
    }

    @Override
    public int getOrder() {
        return order;
    }
}

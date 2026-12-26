package com.example.orders.ai.advisor;

import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.client.advisor.api.AdvisorChain;
import org.springframework.ai.chat.client.advisor.api.BaseAdvisor;

import java.util.regex.Pattern;

/**
 * Replaces contact details and ID numbers in the customer's message with placeholders before the message goes
 * any further: e-mail addresses become [EMAIL], Indian mobile numbers [PHONE], 12-digit numbers (Aadhaar-like)
 * [ID NUMBER] and PAN numbers [PAN].
 *
 * It runs before MessageChatMemoryAdvisor (order HIGHEST_PRECEDENCE + 100, memory is + 200), so the masked text
 * is what the model sees, what the memory table stores and what a ticket's transcript shows. The assistant needs
 * none of these to help: the tools know who the customer is from the login.
 *
 * Order ids (ORD-<uuid>) are safe: a number only counts when it does not touch a letter, digit or hyphen.
 * BaseAdvisor gives both the call and the stream version from before() and after().
 */
public class PiiMaskingAdvisor implements BaseAdvisor {

    private static final Pattern EMAIL = Pattern.compile("[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}");
    private static final Pattern PHONE = Pattern.compile("(?<![\\w-])(?:\\+?91[\\s-]?|0)?[6-9]\\d{4}[\\s-]?\\d{5}(?![\\w-])");
    private static final Pattern ID_NUMBER = Pattern.compile("(?<![\\w-])\\d{4}[\\s-]?\\d{4}[\\s-]?\\d{4}(?![\\w-])");
    private static final Pattern PAN = Pattern.compile("(?<![\\w-])[A-Z]{5}\\d{4}[A-Z](?![\\w-])");

    private final int order;

    public PiiMaskingAdvisor(int order) {
        this.order = order;
    }

    public static String mask(String text) {
        if (text == null || text.isEmpty()) {
            return text;
        }
        String masked = EMAIL.matcher(text).replaceAll("[EMAIL]");
        masked = PHONE.matcher(masked).replaceAll("[PHONE]");
        masked = ID_NUMBER.matcher(masked).replaceAll("[ID NUMBER]");
        return PAN.matcher(masked).replaceAll("[PAN]");
    }

    @Override
    public ChatClientRequest before(ChatClientRequest request, AdvisorChain chain) {
        String text = request.prompt().getUserMessage().getText();
        String masked = mask(text);
        if (masked == null || masked.equals(text)) {
            return request;
        }
        return request.mutate().prompt(request.prompt().augmentUserMessage(masked)).build();
    }

    @Override
    public ChatClientResponse after(ChatClientResponse response, AdvisorChain chain) {
        return response;
    }

    @Override
    public int getOrder() {
        return order;
    }
}

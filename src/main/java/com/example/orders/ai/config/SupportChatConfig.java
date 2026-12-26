package com.example.orders.ai.config;

import com.example.orders.ai.advisor.PiiMaskingAdvisor;
import com.example.orders.ai.advisor.SensitiveInputAdvisor;
import com.example.orders.ai.tools.CustomerTools;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.advisor.MessageChatMemoryAdvisor;
import org.springframework.ai.chat.client.advisor.api.Advisor;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.memory.ChatMemoryRepository;
import org.springframework.ai.chat.memory.MessageWindowChatMemory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;

/**
 * The support assistant's ChatClient (docs/SPRING_AI_PLAN.txt, section 14). Advisors run lowest order first on
 * the way to the model and in reverse on the way back:
 *
 * <pre>
 *  +50  SensitiveInputAdvisor     an OTP, card number, "ignore your instructions"... -> fixed reply, nothing else runs
 * +100  PiiMaskingAdvisor         phone, e-mail, ID numbers -> [PHONE], [EMAIL], ... (before memory: never stored)
 * +200  MessageChatMemoryAdvisor  the chat's last messages from PostgreSQL; saves the new message and the answer
 * +300  ToolCallingAdvisor        added by ChatClient itself: runs the tool loop (CustomerTools), limited by
 *                                 spring.ai.tools.limits; being inside memory, tool calls are not stored as messages
 *       chat model                Groq
 * </pre>
 */
@Configuration
public class SupportChatConfig {

    static final int SENSITIVE_INPUT_ORDER = Ordered.HIGHEST_PRECEDENCE + 50;
    static final int PII_MASKING_ORDER = Ordered.HIGHEST_PRECEDENCE + 100;

    /** Spring AI's default ChatMemory keeps 20 messages; ours keeps orders.ai.support.memory-messages. */
    @Bean
    public ChatMemory chatMemory(ChatMemoryRepository repository, AiProperties properties) {
        return MessageWindowChatMemory.builder()
                .chatMemoryRepository(repository)
                .maxMessages(properties.support().memoryMessages())
                .build();
    }

    @Bean
    public ChatClient supportChatClient(ChatClient.Builder builder, ChatMemory chatMemory, CustomerTools tools) {
        return builder.clone()
                .defaultAdvisors(
                        new SensitiveInputAdvisor(SENSITIVE_INPUT_ORDER),
                        new PiiMaskingAdvisor(PII_MASKING_ORDER),
                        MessageChatMemoryAdvisor.builder(chatMemory)
                                .order(Advisor.DEFAULT_CHAT_MEMORY_PRECEDENCE_ORDER)
                                .build())
                .defaultToolCallbacks(tools.callbacks())
                .build();
    }

    /** No tools and no memory: writes the two-line summary of a chat for a support ticket. */
    @Bean
    public ChatClient supportSummaryClient(ChatClient.Builder builder) {
        return builder.clone().build();
    }
}

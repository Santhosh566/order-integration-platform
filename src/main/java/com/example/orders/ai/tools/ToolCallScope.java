package com.example.orders.ai.tools;

import org.springframework.ai.chat.model.ToolContext;
import org.springframework.security.core.Authentication;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * What the tools of one message may use, passed to them in Spring AI's ToolContext. The model never sees it
 * and cannot change it: who is asking comes from the login token, not from anything the model writes.
 *
 * @param authentication the caller's verified token, put on the tool's thread by SecuredToolCallback
 * @param proposals      changes the tools suggested during this message, sent to the web app afterwards
 */
public record ToolCallScope(Authentication authentication, List<Proposal> proposals) {

    static final String KEY = "toolCallScope";

    public static ToolCallScope of(Authentication authentication) {
        return new ToolCallScope(authentication, new CopyOnWriteArrayList<>());
    }

    /** For ChatClient's .toolContext(...) */
    public Map<String, Object> asToolContext() {
        return Map.of(KEY, this);
    }

    static ToolCallScope from(ToolContext toolContext) {
        if (toolContext != null && toolContext.getContext().get(KEY) instanceof ToolCallScope scope) {
            return scope;
        }
        throw new IllegalStateException("A support tool was called without a ToolCallScope");
    }
}

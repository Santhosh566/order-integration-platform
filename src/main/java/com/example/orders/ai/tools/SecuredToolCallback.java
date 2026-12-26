package com.example.orders.ai.tools;

import com.example.orders.exception.InvalidOrderException;
import com.example.orders.exception.InvalidOrderStateException;
import com.example.orders.exception.NotFoundException;
import com.example.orders.exception.OrderNotFoundException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.tool.execution.ToolExecutionException;
import org.springframework.ai.tool.metadata.ToolMetadata;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import tools.jackson.databind.json.JsonMapper;

import java.util.Map;

/**
 * Runs a support tool as the customer who asked.
 *
 * Spring AI may call a tool on another thread than the HTTP request's: when the answer is streamed, tools run on
 * Reactor's boundedElastic pool, where SecurityContextHolder is empty. This puts the caller's verified token
 * (from ToolCallScope) on the tool's thread for the call and takes it off again, so the tools use the same
 * ownership checks as the REST API (OrderAccessService.findVisible and friends) on whichever thread they run.
 *
 * It also decides what the model hears when a tool fails: the message of a business rule ("only a delivered
 * order can be returned") so it can explain it, and nothing about any other failure.
 */
final class SecuredToolCallback implements ToolCallback {

    private static final Logger log = LoggerFactory.getLogger(SecuredToolCallback.class);
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final ToolCallback delegate;

    SecuredToolCallback(ToolCallback delegate) {
        this.delegate = delegate;
    }

    @Override
    public ToolDefinition getToolDefinition() {
        return delegate.getToolDefinition();
    }

    @Override
    public ToolMetadata getToolMetadata() {
        return delegate.getToolMetadata();
    }

    @Override
    public String call(String toolInput) {
        throw new IllegalStateException("Support tools need a ToolCallScope; call them with a ToolContext");
    }

    @Override
    public String call(String toolInput, ToolContext toolContext) {
        ToolCallScope scope = ToolCallScope.from(toolContext);
        SecurityContext previous = SecurityContextHolder.getContext();
        SecurityContext asCaller = SecurityContextHolder.createEmptyContext();
        asCaller.setAuthentication(scope.authentication());
        SecurityContextHolder.setContext(asCaller);
        String tool = getToolDefinition().name();
        try {
            return delegate.call(toolInput, toolContext);
        } catch (ToolExecutionException e) {
            Throwable cause = e.getCause() == null ? e : e.getCause();
            if (isBusinessRule(cause)) {
                log.info("[AI TOOL] {} refused: {}", tool, cause.getMessage());
                return error(cause.getMessage());
            }
            log.warn("[AI TOOL] {} failed", tool, cause);
            return error("This information is not available right now.");
        } finally {
            SecurityContextHolder.setContext(previous);
        }
    }

    private static boolean isBusinessRule(Throwable e) {
        return e instanceof OrderNotFoundException || e instanceof NotFoundException
                || e instanceof InvalidOrderException || e instanceof InvalidOrderStateException;
    }

    private static String error(String message) {
        return JSON.writeValueAsString(Map.of("error", message == null ? "Not possible" : message));
    }
}

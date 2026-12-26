package com.example.orders.ai.usage;

import com.example.orders.exception.TooManyAttemptsException;
import org.springframework.ai.chat.metadata.Usage;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * How much each user asks of the chat model: messages per hour and tokens per day, per feature (table ai_usage).
 *
 * In the database rather than in memory, so a limit holds however many pods answer: one upsert per message
 * counts it and returns the new count in the same statement, so two pods cannot both let the 31st through.
 * Hours are calendar hours of the database clock ("this hour"), which is what the 429 message says.
 */
@Service
public class AiUsageService {

    public enum Feature { POLICY, SUPPORT }

    private final JdbcTemplate jdbc;

    public AiUsageService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Counts one more message, or refuses it.
     *
     * @param tokensPerDay 0 for no daily budget
     * @throws TooManyAttemptsException when the user is over either limit (429)
     */
    public void admit(String userId, Feature feature, int perHour, long tokensPerDay) {
        if (tokensPerDay > 0 && tokensToday(userId, feature) >= tokensPerDay) {
            throw new TooManyAttemptsException("You have used the assistant a lot today. Please try again tomorrow, "
                    + "or contact our support team.");
        }
        Integer requests = jdbc.queryForObject("insert into ai_usage (user_id, feature, hour, requests) "
                + "values (?, ?, date_trunc('hour', localtimestamp), 1) "
                + "on conflict (user_id, feature, hour) do update set requests = ai_usage.requests + 1 "
                + "returning requests", Integer.class, userId, feature.name());
        if (requests != null && requests > perHour) {
            throw new TooManyAttemptsException("You have sent " + perHour + " messages this hour. "
                    + "Please try again at the start of the next hour.");
        }
    }

    /** Adds the tokens one message cost (every model call it took) to this hour. */
    public void record(String userId, Feature feature, Usage usage) {
        if (usage == null) {
            return;
        }
        long prompt = usage.getPromptTokens() == null ? 0 : usage.getPromptTokens();
        long completion = usage.getCompletionTokens() == null ? 0 : usage.getCompletionTokens();
        if (prompt == 0 && completion == 0) {
            return;
        }
        jdbc.update("insert into ai_usage (user_id, feature, hour, prompt_tokens, completion_tokens) "
                + "values (?, ?, date_trunc('hour', localtimestamp), ?, ?) "
                + "on conflict (user_id, feature, hour) do update set "
                + "prompt_tokens = ai_usage.prompt_tokens + excluded.prompt_tokens, "
                + "completion_tokens = ai_usage.completion_tokens + excluded.completion_tokens",
                userId, feature.name(), prompt, completion);
    }

    public long tokensToday(String userId, Feature feature) {
        Long tokens = jdbc.queryForObject("select coalesce(sum(prompt_tokens + completion_tokens), 0) from ai_usage "
                + "where user_id = ? and feature = ? and hour >= date_trunc('day', localtimestamp)",
                Long.class, userId, feature.name());
        return tokens == null ? 0 : tokens;
    }
}

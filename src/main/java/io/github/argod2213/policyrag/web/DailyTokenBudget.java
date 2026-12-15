package io.github.argod2213.policyrag.web;

import io.github.argod2213.policyrag.config.AppProperties;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Per-user daily budget of model tokens (prompt + completion), reset at midnight UTC.
 *
 * <p>The {@link RateLimiter} caps how <i>often</i> a user can ask; this caps how <i>much model
 * usage</i> a user can consume in a day, which is what the provider bills for. Both are needed: a
 * user under the request limit could still send long questions that pull in many large chunks.
 *
 * <p>How it is used by {@code AnswerService}:
 * <ol>
 *   <li>before a model call, {@link #checkHasBudget(String)} throws {@link TokenBudgetExceededException}
 *       (HTTP 429) when the user has already used the whole budget today;</li>
 *   <li>after the call, {@link #record(String, long)} adds the tokens the call used.</li>
 * </ol>
 * It is a soft cap: the cost of a call is only known after it, so the call that crosses the limit is
 * allowed and the next one is rejected. Cached answers, blocked questions and "not found" answers that
 * skipped the model cost nothing and are not counted.
 *
 * <p>State is in memory, per instance, and lost on restart. A shared budget would keep the counter in
 * Redis ({@code INCRBY user:day tokens} with an expiry at the end of the day) or in a database table.
 */
@Component
public class DailyTokenBudget {

    /** One usage counter per username. ConcurrentHashMap because many request threads use it at once. */
    private final Map<String, DailyUsage> usageByUser = new ConcurrentHashMap<>();
    private final AppProperties.TokenBudget config;
    private final Clock clock;

    @Autowired
    public DailyTokenBudget(AppProperties properties) {
        this(properties, Clock.systemUTC());
    }

    DailyTokenBudget(AppProperties properties, Clock clock) {
        this.config = properties.tokenBudget();
        this.clock = clock;
    }

    /**
     * Rejects the request when the user has no budget left today.
     *
     * @throws TokenBudgetExceededException with the time until the budget resets
     */
    public void checkHasBudget(String user) {
        if (!config.enabled()) {
            return;
        }
        long used = usedToday(user);
        if (used >= config.dailyTokensPerUser()) {
            throw new TokenBudgetExceededException(config.dailyTokensPerUser(), timeUntilReset());
        }
    }

    /** Adds the tokens one model call used to the user's total for today. */
    public void record(String user, long tokens) {
        if (!config.enabled() || tokens <= 0) {
            return;
        }
        // computeIfAbsent is atomic, so two first calls from the same user share one counter.
        DailyUsage usage = usageByUser.computeIfAbsent(user, ignored -> new DailyUsage());
        usage.add(today(), tokens);
    }

    /** Tokens the user has used since midnight UTC. */
    public long usedToday(String user) {
        DailyUsage usage = usageByUser.get(user);
        if (usage == null) {
            return 0;
        }
        return usage.usedOn(today());
    }

    private LocalDate today() {
        return LocalDate.ofInstant(clock.instant(), ZoneOffset.UTC);
    }

    private Duration timeUntilReset() {
        Instant now = clock.instant();
        Instant nextMidnight = today().plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant();
        return Duration.between(now, nextMidnight);
    }

    /**
     * Token count for one user and one day. When a new day starts the counter starts again from 0.
     * Methods are {@code synchronized} so two concurrent calls for the same user never lose an update
     * (a plain "read, add, write" from two threads could drop one of the additions).
     */
    static final class DailyUsage {
        private LocalDate day;
        private long tokens;

        synchronized void add(LocalDate today, long moreTokens) {
            if (!today.equals(day)) {
                day = today;
                tokens = 0;
            }
            tokens = tokens + moreTokens;
        }

        synchronized long usedOn(LocalDate today) {
            if (!today.equals(day)) {
                return 0;
            }
            return tokens;
        }
    }
}

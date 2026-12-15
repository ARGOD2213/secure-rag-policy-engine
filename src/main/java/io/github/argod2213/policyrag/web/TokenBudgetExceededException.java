package io.github.argod2213.policyrag.web;

import java.time.Duration;

/** Thrown when a user has used their whole daily model-token budget. Mapped to 429 with Retry-After. */
public class TokenBudgetExceededException extends RuntimeException {

    private final Duration retryAfter;

    public TokenBudgetExceededException(long dailyLimit, Duration retryAfter) {
        super("Daily model token budget of " + dailyLimit + " tokens is used up; it resets at midnight UTC");
        this.retryAfter = retryAfter;
    }

    public long retryAfterSeconds() {
        return Math.max(1, (long) Math.ceil(retryAfter.toMillis() / 1000.0));
    }
}

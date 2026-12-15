package io.github.argod2213.policyrag.web;

import io.github.argod2213.policyrag.config.AppProperties;
import io.github.argod2213.policyrag.support.MutableClock;
import io.github.argod2213.policyrag.support.TestProperties;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RateLimiterTest {

    private final MutableClock clock = new MutableClock(Instant.parse("2026-01-01T00:00:00Z"));

    @Test
    void allowsBurstUpToTheLimitThenRejectsWithRetryAfter() {
        RateLimiter limiter = new RateLimiter(limit(true, 3), clock);
        for (int i = 0; i < 3; i++) {
            limiter.acquire("alice");
        }
        assertThatThrownBy(() -> limiter.acquire("alice"))
                .isInstanceOfSatisfying(RateLimitExceededException.class,
                        e -> assertThat(e.retryAfterSeconds()).isEqualTo(20));
    }

    @Test
    void tokensRefillOverTime() {
        RateLimiter limiter = new RateLimiter(limit(true, 3), clock);
        for (int i = 0; i < 3; i++) {
            limiter.acquire("alice");
        }
        clock.advance(Duration.ofSeconds(20));
        assertThatCode(() -> limiter.acquire("alice")).doesNotThrowAnyException();
        assertThatThrownBy(() -> limiter.acquire("alice")).isInstanceOf(RateLimitExceededException.class);
    }

    @Test
    void usersHaveSeparateBuckets() {
        RateLimiter limiter = new RateLimiter(limit(true, 1), clock);
        limiter.acquire("alice");
        assertThatCode(() -> limiter.acquire("hana")).doesNotThrowAnyException();
        assertThatThrownBy(() -> limiter.acquire("alice")).isInstanceOf(RateLimitExceededException.class);
    }

    @Test
    void canBeDisabled() {
        RateLimiter limiter = new RateLimiter(limit(false, 1), clock);
        for (int i = 0; i < 10; i++) {
            limiter.acquire("alice");
        }
    }

    private static AppProperties limit(boolean enabled, int perMinute) {
        AppProperties d = TestProperties.defaults();
        return new AppProperties(d.security(), d.rag(), d.ingestion(), d.seed(), d.guard(),
                new AppProperties.RateLimit(enabled, perMinute), d.cache(), d.tokenBudget());
    }
}

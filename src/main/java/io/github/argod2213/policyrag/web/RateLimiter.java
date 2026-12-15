package io.github.argod2213.policyrag.web;

import io.github.argod2213.policyrag.config.AppProperties;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Per-user token bucket for {@code POST /api/ask}. Each user gets {@code N} requests per minute,
 * refilled continuously, so short bursts are allowed but sustained abuse (and the model bill that
 * comes with it) is capped. A rejected call costs no retrieval and no model tokens.
 *
 * <p>State is in memory, so with several instances each one enforces its own limit (the effective
 * limit is N x instances). A shared limit would move the bucket to Redis (an atomic Lua script or
 * {@code INCR} + {@code EXPIRE} per window) or to the API gateway / load balancer.
 */
@Component
public class RateLimiter {

    private static final Duration IDLE_EVICTION = Duration.ofMinutes(10);

    private final Map<String, Bucket> buckets = new ConcurrentHashMap<>();
    private final AppProperties.RateLimit config;
    private final Clock clock;

    @Autowired
    public RateLimiter(AppProperties properties) {
        this(properties, Clock.systemUTC());
    }

    RateLimiter(AppProperties properties, Clock clock) {
        this.config = properties.rateLimit();
        this.clock = clock;
    }

    /**
     * Takes one token for the given user.
     *
     * @throws RateLimitExceededException when the user has no tokens left
     */
    public void acquire(String user) {
        if (!config.enabled()) {
            return;
        }
        long now = clock.millis();
        if (buckets.size() > 10_000) {
            buckets.values().removeIf(b -> b.idleSince(now) > IDLE_EVICTION.toMillis());
        }
        Bucket bucket = buckets.computeIfAbsent(user, u -> new Bucket(config.askRequestsPerMinute(), now));
        long waitMillis = bucket.tryTake(now);
        if (waitMillis > 0) {
            throw new RateLimitExceededException(Duration.ofMillis(waitMillis));
        }
    }

    /** Classic token bucket with continuous refill. Synchronized per user, so users don't contend. */
    static final class Bucket {
        private final double capacity;
        private final double refillPerMilli;
        private double tokens;
        private long lastRefill;

        Bucket(int perMinute, long now) {
            this.capacity = perMinute;
            this.refillPerMilli = perMinute / 60_000.0;
            this.tokens = perMinute;
            this.lastRefill = now;
        }

        /** @return 0 if a token was taken, otherwise milliseconds until the next token. */
        synchronized long tryTake(long now) {
            tokens = Math.min(capacity, tokens + (now - lastRefill) * refillPerMilli);
            lastRefill = now;
            if (tokens >= 1) {
                tokens -= 1;
                return 0;
            }
            return (long) Math.ceil((1 - tokens) / refillPerMilli);
        }

        synchronized long idleSince(long now) {
            return now - lastRefill;
        }
    }
}

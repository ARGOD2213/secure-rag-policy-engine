package io.github.argod2213.policyrag.web;

import io.github.argod2213.policyrag.config.AppProperties;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Per-user token bucket for {@code POST /api/ask}, the endpoint that costs model tokens.
 *
 * <p>How a token bucket works: each user has a bucket that holds at most N tokens (N = requests per
 * minute, default 30). Every request takes one token. Tokens flow back in continuously
 * (N per minute). So a user can burst up to N requests at once, but cannot keep going faster than
 * N per minute. When the bucket is empty the request is rejected with 429 and {@code Retry-After}.
 * A rejected call costs no retrieval and no model tokens, because the check runs first.
 *
 * <p>State is in memory, so with several instances each one enforces its own limit (the effective
 * limit is N x instances). A shared limit would move the bucket to Redis (an atomic Lua script, or
 * {@code INCR} + {@code EXPIRE} per window) or to the API gateway / load balancer.
 */
@Component
public class RateLimiter {

    private static final Duration IDLE_EVICTION = Duration.ofMinutes(10);

    /** Above this many tracked users, buckets idle for {@link #IDLE_EVICTION} are dropped to bound memory. */
    private static final int MAX_TRACKED_USERS = 10_000;

    /** One bucket per username. ConcurrentHashMap because many request threads use it at once. */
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
        if (buckets.size() > MAX_TRACKED_USERS) {
            removeIdleBuckets(now);
        }

        // computeIfAbsent is atomic: two first requests from the same user at the same moment
        // still share one bucket, so neither can get a fresh full bucket of its own.
        Bucket bucket = buckets.computeIfAbsent(user, ignored -> new Bucket(config.askRequestsPerMinute(), now));

        long waitMillis = bucket.tryTake(now);
        if (waitMillis > 0) {
            throw new RateLimitExceededException(Duration.ofMillis(waitMillis));
        }
    }

    private void removeIdleBuckets(long now) {
        Iterator<Bucket> iterator = buckets.values().iterator();
        while (iterator.hasNext()) {
            Bucket bucket = iterator.next();
            if (bucket.idleMillis(now) > IDLE_EVICTION.toMillis()) {
                iterator.remove();
            }
        }
    }

    /**
     * Classic token bucket with continuous refill. Methods are {@code synchronized} on the bucket,
     * so two requests from the same user cannot both take the last token, while different users
     * never wait on each other.
     */
    static final class Bucket {
        private final double capacity;
        private final double refillPerMilli;
        private double tokens;
        private long lastRefill;

        Bucket(int perMinute, long now) {
            this.capacity = perMinute;
            this.refillPerMilli = perMinute / 60_000.0;
            this.tokens = perMinute;   // a new user starts with a full bucket
            this.lastRefill = now;
        }

        /** @return 0 if a token was taken, otherwise milliseconds until the next token is available. */
        synchronized long tryTake(long now) {
            // Refill for the time that passed since the last call, never above capacity.
            long elapsedMillis = now - lastRefill;
            tokens = Math.min(capacity, tokens + elapsedMillis * refillPerMilli);
            lastRefill = now;

            if (tokens >= 1) {
                tokens = tokens - 1;
                return 0;
            }
            double missingTokens = 1 - tokens;
            return (long) Math.ceil(missingTokens / refillPerMilli);
        }

        synchronized long idleMillis(long now) {
            return now - lastRefill;
        }
    }
}

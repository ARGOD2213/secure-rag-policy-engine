package io.github.argod2213.policyrag.security;

import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Remembers refresh-token ids ({@code jti}) that were already used or revoked, until they would
 * have expired anyway. This gives single-use refresh tokens (rotation) and logout without keeping
 * a session per user.
 *
 * <p>It is in memory, so it is per instance and lost on restart. With more than one instance the
 * same interface would be backed by Redis ({@code SET jti 1 NX EX <ttl>}), which keeps the
 * "first use wins" check atomic across instances.
 */
@Component
public class RefreshTokenStore {

    private final Map<String, Instant> consumed = new ConcurrentHashMap<>();
    private final Clock clock;

    public RefreshTokenStore() {
        this(Clock.systemUTC());
    }

    RefreshTokenStore(Clock clock) {
        this.clock = clock;
    }

    /**
     * Atomically marks the token id as used.
     *
     * @return {@code true} for the first use, {@code false} if it was already used or revoked
     */
    public boolean consume(String jti, Instant expiresAt) {
        purgeExpired();
        return consumed.putIfAbsent(jti, expiresAt) == null;
    }

    public boolean isConsumed(String jti) {
        return consumed.containsKey(jti);
    }

    int size() {
        return consumed.size();
    }

    private void purgeExpired() {
        Instant now = clock.instant();
        consumed.values().removeIf(expiry -> expiry.isBefore(now));
    }
}

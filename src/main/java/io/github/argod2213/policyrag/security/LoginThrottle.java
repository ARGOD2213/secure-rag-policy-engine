package io.github.argod2213.policyrag.security;

import io.github.argod2213.policyrag.config.AppProperties;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Iterator;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Brute-force protection for {@code POST /api/auth/token}.
 *
 * <p>After {@code maxFailures} wrong passwords in a row (default 5) for one username, that username is
 * locked for {@code lockDuration} (default 15 minutes): every login attempt gets 429 with
 * {@code Retry-After}, even with the right password. A successful login resets the count.
 *
 * <p>Failures are counted for unknown usernames too, so the 429 does not reveal which usernames exist.
 * Trade-off: someone who knows a username can lock that user out for 15 minutes; the lock is temporary
 * on purpose. A per-IP limit at the load balancer would complement this.
 *
 * <p>State is in memory and per instance, like the other limits.
 */
@Component
public class LoginThrottle {

    /** Above this many tracked usernames, entries that are neither locked nor recently failing are dropped. */
    private static final int MAX_TRACKED_USERNAMES = 10_000;

    private final Map<String, FailedLogins> failuresByUsername = new ConcurrentHashMap<>();
    private final AppProperties.LoginThrottle config;
    private final Clock clock;

    @Autowired
    public LoginThrottle(AppProperties properties) {
        this(properties, Clock.systemUTC());
    }

    LoginThrottle(AppProperties properties, Clock clock) {
        this.config = properties.security().loginThrottle();
        this.clock = clock;
    }

    /**
     * Rejects the attempt while the username is locked.
     *
     * @throws LoginLockedException with the time until the lock ends
     */
    public void checkNotLocked(String username) {
        if (!config.enabled()) {
            return;
        }
        FailedLogins failures = failuresByUsername.get(key(username));
        if (failures == null) {
            return;
        }
        Duration remaining = failures.lockRemaining(clock.instant());
        if (!remaining.isZero()) {
            throw new LoginLockedException(remaining);
        }
    }

    /** Counts one wrong password (or unknown username). Locks the username when the limit is reached. */
    public void recordFailure(String username) {
        if (!config.enabled()) {
            return;
        }
        Instant now = clock.instant();
        if (failuresByUsername.size() > MAX_TRACKED_USERNAMES) {
            removeStaleEntries(now);
        }
        // computeIfAbsent is atomic, so concurrent first failures for one username share one counter.
        FailedLogins failures = failuresByUsername.computeIfAbsent(key(username), ignored -> new FailedLogins());
        failures.add(now, config.maxFailures(), config.lockDuration());
    }

    /** A correct password clears the failure count. */
    public void recordSuccess(String username) {
        failuresByUsername.remove(key(username));
    }

    /** Usernames are case-insensitive in the user store, so "Alice" and "alice" share one counter. */
    private static String key(String username) {
        return username.strip().toLowerCase(Locale.ROOT);
    }

    private void removeStaleEntries(Instant now) {
        Iterator<FailedLogins> iterator = failuresByUsername.values().iterator();
        while (iterator.hasNext()) {
            if (iterator.next().isStale(now, config.lockDuration())) {
                iterator.remove();
            }
        }
    }

    /**
     * Consecutive failures for one username. {@code synchronized} so two wrong passwords sent at the
     * same moment are both counted.
     */
    static final class FailedLogins {
        private int count;
        private Instant lastFailureAt = Instant.EPOCH;
        private Instant lockedUntil = Instant.EPOCH;

        synchronized void add(Instant now, int maxFailures, Duration lockDuration) {
            if (!lockedUntil.equals(Instant.EPOCH) && !now.isBefore(lockedUntil)) {
                // A previous lock has ended: start counting again from zero.
                count = 0;
                lockedUntil = Instant.EPOCH;
            }
            count = count + 1;
            lastFailureAt = now;
            if (count >= maxFailures) {
                lockedUntil = now.plus(lockDuration);
            }
        }

        /** @return how long the lock still lasts, or {@link Duration#ZERO} when not locked */
        synchronized Duration lockRemaining(Instant now) {
            if (now.isBefore(lockedUntil)) {
                return Duration.between(now, lockedUntil);
            }
            return Duration.ZERO;
        }

        synchronized boolean isStale(Instant now, Duration lockDuration) {
            boolean locked = now.isBefore(lockedUntil);
            boolean recentFailure = now.isBefore(lastFailureAt.plus(lockDuration));
            return !locked && !recentFailure;
        }
    }
}

package io.github.argod2213.policyrag.security;

import io.github.argod2213.policyrag.config.AppProperties;
import io.github.argod2213.policyrag.support.MutableClock;
import io.github.argod2213.policyrag.support.TestProperties;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LoginThrottleTest {

    private final MutableClock clock = new MutableClock(Instant.parse("2026-01-01T10:00:00Z"));

    @Test
    void locksAfterMaxFailuresWithRetryAfterForTheLockDuration() {
        LoginThrottle throttle = throttle(true);
        for (int i = 0; i < 4; i++) {
            throttle.recordFailure("alice");
        }
        assertThatCode(() -> throttle.checkNotLocked("alice")).doesNotThrowAnyException();

        throttle.recordFailure("alice");   // 5th failure

        assertThatThrownBy(() -> throttle.checkNotLocked("alice"))
                .isInstanceOfSatisfying(LoginLockedException.class,
                        e -> assertThat(e.retryAfterSeconds()).isEqualTo(Duration.ofMinutes(15).toSeconds()));
    }

    @Test
    void lockEndsAfterTheLockDurationAndCountingStartsAgain() {
        LoginThrottle throttle = throttle(true);
        for (int i = 0; i < 5; i++) {
            throttle.recordFailure("alice");
        }
        clock.advance(Duration.ofMinutes(15));

        assertThatCode(() -> throttle.checkNotLocked("alice")).doesNotThrowAnyException();
        throttle.recordFailure("alice");   // first failure of a new round, not a new lock
        assertThatCode(() -> throttle.checkNotLocked("alice")).doesNotThrowAnyException();
    }

    @Test
    void successfulLoginResetsTheCount() {
        LoginThrottle throttle = throttle(true);
        for (int i = 0; i < 4; i++) {
            throttle.recordFailure("alice");
        }
        throttle.recordSuccess("alice");
        throttle.recordFailure("alice");

        assertThatCode(() -> throttle.checkNotLocked("alice")).doesNotThrowAnyException();
    }

    @Test
    void usernamesAreCaseInsensitiveAndIndependent() {
        LoginThrottle throttle = throttle(true);
        for (int i = 0; i < 5; i++) {
            throttle.recordFailure(i % 2 == 0 ? "Alice" : "alice ");
        }

        assertThatThrownBy(() -> throttle.checkNotLocked("ALICE")).isInstanceOf(LoginLockedException.class);
        assertThatCode(() -> throttle.checkNotLocked("hana")).doesNotThrowAnyException();
    }

    @Test
    void canBeDisabled() {
        LoginThrottle throttle = throttle(false);
        for (int i = 0; i < 50; i++) {
            throttle.recordFailure("alice");
        }
        assertThatCode(() -> throttle.checkNotLocked("alice")).doesNotThrowAnyException();
    }

    private LoginThrottle throttle(boolean enabled) {
        AppProperties defaults = TestProperties.defaults();
        AppProperties.Security security = defaults.security();
        AppProperties.Security withThrottle = new AppProperties.Security(security.jwtSecret(), security.issuer(),
                security.tokenTtl(), security.refreshTokenTtl(), security.users(),
                new AppProperties.LoginThrottle(enabled, 5, Duration.ofMinutes(15)));
        AppProperties props = new AppProperties(withThrottle, defaults.rag(), defaults.ingestion(), defaults.seed(),
                defaults.guard(), defaults.rateLimit(), defaults.cache(), defaults.tokenBudget());
        return new LoginThrottle(props, clock);
    }
}

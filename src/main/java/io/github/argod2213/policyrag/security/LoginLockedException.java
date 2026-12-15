package io.github.argod2213.policyrag.security;

import java.time.Duration;

/** Thrown while a username is locked after too many failed logins. Mapped to 429 with Retry-After. */
public class LoginLockedException extends RuntimeException {

    private final Duration retryAfter;

    public LoginLockedException(Duration retryAfter) {
        super("Too many failed login attempts; try again later");
        this.retryAfter = retryAfter;
    }

    public long retryAfterSeconds() {
        return Math.max(1, (long) Math.ceil(retryAfter.toMillis() / 1000.0));
    }
}

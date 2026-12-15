package io.github.argod2213.policyrag.security;

import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class RefreshTokenStoreTest {

    private static final Instant NOW = Instant.parse("2026-01-01T10:00:00Z");

    @Test
    void aTokenIdCanBeConsumedOnlyOnce() {
        RefreshTokenStore store = new RefreshTokenStore(Clock.fixed(NOW, ZoneOffset.UTC));
        assertThat(store.consume("jti-1", NOW.plusSeconds(60))).isTrue();
        assertThat(store.consume("jti-1", NOW.plusSeconds(60))).isFalse();
        assertThat(store.isConsumed("jti-1")).isTrue();
    }

    @Test
    void expiredEntriesArePurged() {
        RefreshTokenStore store = new RefreshTokenStore(Clock.fixed(NOW, ZoneOffset.UTC));
        store.consume("old", NOW.minusSeconds(1));
        store.consume("new", NOW.plusSeconds(60));
        assertThat(store.size()).isEqualTo(1);
        assertThat(store.isConsumed("old")).isFalse();
    }

    @Test
    void concurrentReplayHasExactlyOneWinner() throws Exception {
        RefreshTokenStore store = new RefreshTokenStore(Clock.fixed(NOW, ZoneOffset.UTC));
        AtomicInteger winners = new AtomicInteger();
        try (ExecutorService pool = Executors.newFixedThreadPool(8)) {
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < 64; i++) {
                futures.add(pool.submit(() -> {
                    if (store.consume("same", NOW.plusSeconds(60))) {
                        winners.incrementAndGet();
                    }
                }));
            }
            for (Future<?> f : futures) {
                f.get();
            }
        }
        assertThat(winners.get()).isEqualTo(1);
    }
}

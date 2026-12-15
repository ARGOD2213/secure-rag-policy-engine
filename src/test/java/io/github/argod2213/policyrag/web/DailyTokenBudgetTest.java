package io.github.argod2213.policyrag.web;

import io.github.argod2213.policyrag.config.AppProperties;
import io.github.argod2213.policyrag.support.MutableClock;
import io.github.argod2213.policyrag.support.TestProperties;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DailyTokenBudgetTest {

    // 18:00 UTC, so the budget resets in 6 hours.
    private final MutableClock clock = new MutableClock(Instant.parse("2026-01-01T18:00:00Z"));

    @Test
    void userUnderTheBudgetMayAsk() {
        DailyTokenBudget budget = budget(true, 1000);
        budget.record("alice", 999);

        assertThatCode(() -> budget.checkHasBudget("alice")).doesNotThrowAnyException();
        assertThat(budget.usedToday("alice")).isEqualTo(999);
    }

    @Test
    void userWhoUsedTheWholeBudgetIsRejectedUntilMidnightUtc() {
        DailyTokenBudget budget = budget(true, 1000);
        budget.record("alice", 600);
        budget.record("alice", 600);   // soft cap: the call that crosses the limit was allowed

        assertThatThrownBy(() -> budget.checkHasBudget("alice"))
                .isInstanceOfSatisfying(TokenBudgetExceededException.class,
                        e -> assertThat(e.retryAfterSeconds()).isEqualTo(Duration.ofHours(6).toSeconds()))
                .hasMessageContaining("1000");
    }

    @Test
    void budgetIsPerUser() {
        DailyTokenBudget budget = budget(true, 1000);
        budget.record("alice", 5000);

        assertThatCode(() -> budget.checkHasBudget("hana")).doesNotThrowAnyException();
        assertThat(budget.usedToday("hana")).isZero();
    }

    @Test
    void budgetResetsWhenANewUtcDayStarts() {
        DailyTokenBudget budget = budget(true, 1000);
        budget.record("alice", 5000);

        clock.advance(Duration.ofHours(6));   // 00:00 UTC next day

        assertThat(budget.usedToday("alice")).isZero();
        assertThatCode(() -> budget.checkHasBudget("alice")).doesNotThrowAnyException();
        budget.record("alice", 10);
        assertThat(budget.usedToday("alice")).isEqualTo(10);
    }

    @Test
    void disabledBudgetNeverRejectsAndCountsNothing() {
        DailyTokenBudget budget = budget(false, 1);
        budget.record("alice", 5000);

        assertThatCode(() -> budget.checkHasBudget("alice")).doesNotThrowAnyException();
        assertThat(budget.usedToday("alice")).isZero();
    }

    @Test
    void concurrentRecordsForOneUserAreNotLost() throws Exception {
        DailyTokenBudget budget = budget(true, Long.MAX_VALUE);
        int threads = 8;
        int callsPerThread = 1000;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<?>> futures = new ArrayList<>();
        for (int t = 0; t < threads; t++) {
            futures.add(pool.submit(() -> {
                start.await();
                for (int i = 0; i < callsPerThread; i++) {
                    budget.record("alice", 3);
                }
                return null;
            }));
        }
        start.countDown();
        for (Future<?> future : futures) {
            future.get(10, TimeUnit.SECONDS);
        }
        pool.shutdown();

        assertThat(budget.usedToday("alice")).isEqualTo(3L * threads * callsPerThread);
    }

    private DailyTokenBudget budget(boolean enabled, long dailyTokens) {
        AppProperties defaults = TestProperties.defaults();
        AppProperties props = new AppProperties(defaults.security(), defaults.rag(), defaults.ingestion(),
                defaults.seed(), defaults.guard(), defaults.rateLimit(), defaults.cache(),
                new AppProperties.TokenBudget(enabled, dailyTokens));
        return new DailyTokenBudget(props, clock);
    }
}

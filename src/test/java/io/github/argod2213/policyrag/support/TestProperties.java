package io.github.argod2213.policyrag.support;

import io.github.argod2213.policyrag.config.AppProperties;

import java.time.Duration;
import java.util.List;

/** Builds {@link AppProperties} for plain unit tests (no Spring context). */
public final class TestProperties {

    private TestProperties() {
    }

    public static AppProperties defaults() {
        return withGuard(new AppProperties.Guard(true, true));
    }

    public static AppProperties withGuard(AppProperties.Guard guard) {
        return new AppProperties(
                new AppProperties.Security("x".repeat(32), "test", Duration.ofMinutes(15), Duration.ofHours(8), List.of(),
                        new AppProperties.LoginThrottle(true, 5, Duration.ofMinutes(15))),
                new AppProperties.Rag(5, 10, 0.3, 600, true, 60, new AppProperties.Rerank(true, 20, 0.5), 0.5),
                new AppProperties.Ingestion(350, 200, 10, 40),
                new AppProperties.Seed(false, "classpath:seed/*.md"),
                guard,
                new AppProperties.RateLimit(true, 30),
                new AppProperties.AnswerCache(true, Duration.ofMinutes(10), 1000),
                new AppProperties.TokenBudget(true, 200_000));
    }
}

package io.github.argod2213.policyrag.rag;

import io.github.argod2213.policyrag.access.Audience;
import io.github.argod2213.policyrag.config.AppProperties;
import io.github.argod2213.policyrag.document.CorpusChangedEvent;
import io.github.argod2213.policyrag.support.MutableClock;
import io.github.argod2213.policyrag.support.TestProperties;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

class AnswerCacheTest {

    private static final Set<Audience> EMPLOYEE = EnumSet.of(Audience.PUBLIC, Audience.EMPLOYEE);
    private static final Set<Audience> HR = EnumSet.of(Audience.PUBLIC, Audience.EMPLOYEE, Audience.HR);

    private final MutableClock clock = new MutableClock(Instant.parse("2026-01-01T00:00:00Z"));
    private final AnswerCache cache = new AnswerCache(TestProperties.defaults(), clock);
    private final AtomicInteger loads = new AtomicInteger();

    @Test
    void repeatedQuestionIsServedFromCacheEvenWithDifferentSpacingAndCase() {
        AnswerResponse first = cache.get("What is PTO?", 5, EMPLOYEE, () -> load("a"));
        AnswerResponse second = cache.get("  what   is pto? ", 5, EMPLOYEE, () -> load("b"));

        assertThat(second).isSameAs(first);
        assertThat(loads).hasValue(1);
    }

    @Test
    void entriesAreIsolatedByAudienceSet() {
        cache.get("salary band L3?", 5, HR, () -> load("HR answer with $135,000"));
        AnswerResponse employee = cache.get("salary band L3?", 5, EMPLOYEE, () -> load("not found"));

        assertThat(employee.answer()).isEqualTo("not found");
        assertThat(loads).hasValue(2);
        assertThat(AnswerCache.key("q", 5, EnumSet.of(Audience.HR, Audience.PUBLIC)))
                .isEqualTo(AnswerCache.key("q", 5, EnumSet.of(Audience.PUBLIC, Audience.HR)));
    }

    @Test
    void topKIsPartOfTheKey() {
        cache.get("q", 5, EMPLOYEE, () -> load("a"));
        cache.get("q", 10, EMPLOYEE, () -> load("b"));
        assertThat(loads).hasValue(2);
    }

    @Test
    void entriesExpireAfterTtl() {
        cache.get("q", 5, EMPLOYEE, () -> load("a"));
        clock.advance(Duration.ofMinutes(11));
        cache.get("q", 5, EMPLOYEE, () -> load("b"));
        assertThat(loads).hasValue(2);
    }

    @Test
    void corpusChangeClearsTheCache() {
        cache.get("q", 5, EMPLOYEE, () -> load("a"));
        cache.onCorpusChanged(new CorpusChangedEvent(UUID.randomUUID(), CorpusChangedEvent.Change.INGESTED));
        cache.get("q", 5, EMPLOYEE, () -> load("b"));
        assertThat(loads).hasValue(2);
    }

    @Test
    void answerComputedBeforeACorpusChangeIsNotStoredAfterIt() {
        cache.get("q", 5, EMPLOYEE, () -> {
            // The corpus changes while this request is still running.
            cache.clear();
            return load("stale");
        });
        assertThat(cache.size()).isZero();
    }

    @Test
    void sizeIsBounded() {
        AnswerCache small = new AnswerCache(withCache(new AppProperties.AnswerCache(true, Duration.ofMinutes(5), 2)), clock);
        small.get("a", 5, EMPLOYEE, () -> load("a"));
        small.get("b", 5, EMPLOYEE, () -> load("b"));
        small.get("c", 5, EMPLOYEE, () -> load("c"));
        assertThat(small.size()).isEqualTo(2);
    }

    @Test
    void canBeDisabled() {
        AnswerCache off = new AnswerCache(withCache(new AppProperties.AnswerCache(false, Duration.ofMinutes(5), 10)), clock);
        off.get("q", 5, EMPLOYEE, () -> load("a"));
        off.get("q", 5, EMPLOYEE, () -> load("a"));
        assertThat(loads).hasValue(2);
    }

    private AnswerResponse load(String answer) {
        loads.incrementAndGet();
        return new AnswerResponse("q", answer, false, LlmAnswer.Confidence.LOW, List.of(), 0, List.of());
    }

    private static AppProperties withCache(AppProperties.AnswerCache cacheConfig) {
        AppProperties d = TestProperties.defaults();
        return new AppProperties(d.security(), d.rag(), d.ingestion(), d.seed(), d.guard(), d.rateLimit(), cacheConfig,
                d.tokenBudget());
    }
}

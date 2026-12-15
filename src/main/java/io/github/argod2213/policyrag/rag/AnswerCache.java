package io.github.argod2213.policyrag.rag;

import io.github.argod2213.policyrag.access.Audience;
import io.github.argod2213.policyrag.config.AppProperties;
import io.github.argod2213.policyrag.document.CorpusChangedEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionalEventListener;

import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Supplier;

/**
 * Small in-process cache of final answers, so the same FAQ asked by many employees costs one
 * retrieval and one model call instead of many.
 *
 * <p><b>Security: the key includes the caller's visible audiences.</b> Key format:
 * {@code normalized question | sorted audiences | topK}. Two users asking the same question with
 * different roles get different entries, so an HR user's cached answer is never served to an
 * employee.
 *
 * <p><b>Limits:</b> entries expire after a TTL (default 10 minutes) and, past {@code maxEntries},
 * the least recently used entry is evicted.
 *
 * <p><b>Invalidation:</b> any ingest or delete publishes a {@link CorpusChangedEvent}; the whole
 * cache is cleared after that transaction commits. A "generation" counter closes one race: a
 * request that started before the change must not put its (now stale) answer back after the clear.
 *
 * <p><b>Thread safety:</b> every method that touches {@code entries} is {@code synchronized}. The
 * slow part (retrieval + model call in {@code loader}) runs outside the lock, so requests do not
 * wait on each other. Two identical requests at the same moment may both compute the answer; that
 * is accepted (it wastes one model call, it never returns a wrong answer).
 *
 * <p>The cache is per instance. With several instances the same key would go into Redis, with the
 * TTL as the key expiry and a corpus version number in the key instead of the generation counter.
 */
@Component
public class AnswerCache {

    private static final Logger log = LoggerFactory.getLogger(AnswerCache.class);

    private final AppProperties.AnswerCache config;
    private final Clock clock;

    /** Bumped on every clear. A load that started in an older generation must not be stored. */
    private long generation = 0;

    /** Guarded by {@code this}. Access-ordered, so the first entry is always the least recently used. */
    private final LinkedHashMap<String, Entry> entries;

    @Autowired
    public AnswerCache(AppProperties properties) {
        this(properties, Clock.systemUTC());
    }

    AnswerCache(AppProperties properties, Clock clock) {
        this.config = properties.cache();
        this.clock = clock;
        // accessOrder = true: get() moves an entry to the end, so the head is the least recently used.
        this.entries = new LinkedHashMap<>(16, 0.75f, true);
    }

    /** Returns the cached answer for this key, or runs {@code loader}, stores its answer and returns it. */
    public AnswerResponse get(String question, int topK, Set<Audience> visible, Supplier<AnswerResponse> loader) {
        if (!config.enabled()) {
            return loader.get();
        }
        String key = key(question, topK, visible);

        AnswerResponse cached = lookup(key);
        if (cached != null) {
            return cached;
        }

        long generationAtStart = currentGeneration();
        AnswerResponse fresh = loader.get();   // slow: retrieval + model call, outside the lock

        // Answers with security or quality warnings are not reused: they are rare and worth recomputing.
        if (fresh.warnings().isEmpty()) {
            store(key, fresh, generationAtStart);
        }
        return fresh;
    }

    /**
     * Runs after the ingest/delete transaction commits (not before), so a request can never cache
     * an answer built from data that was later rolled back. {@code fallbackExecution = true} also
     * runs it when the event is published outside a transaction.
     */
    @TransactionalEventListener(fallbackExecution = true)
    public void onCorpusChanged(CorpusChangedEvent event) {
        clear();
        log.debug("Answer cache cleared after {} of {}", event.change(), event.documentId());
    }

    public synchronized void clear() {
        generation = generation + 1;
        entries.clear();
    }

    synchronized int size() {
        return entries.size();
    }

    /** Builds the cache key. Case and extra spaces in the question do not matter; audience order does not either. */
    static String key(String question, int topK, Set<Audience> visible) {
        String normalizedQuestion = question.strip().toLowerCase(Locale.ROOT).replaceAll("\\s+", " ");
        Set<Audience> sortedAudiences = new TreeSet<>(visible);
        return normalizedQuestion + '|' + sortedAudiences + '|' + topK;
    }

    private synchronized long currentGeneration() {
        return generation;
    }

    /** @return the cached answer, or {@code null} when there is none or it has expired */
    private synchronized AnswerResponse lookup(String key) {
        Entry entry = entries.get(key);
        if (entry == null) {
            return null;
        }
        if (entry.expiresAt().isBefore(clock.instant())) {
            entries.remove(key);
            return null;
        }
        return entry.response();
    }

    private synchronized void store(String key, AnswerResponse response, long generationAtStart) {
        if (generation != generationAtStart) {
            // The corpus changed while this answer was being computed; it may be stale, so drop it.
            return;
        }
        entries.put(key, new Entry(response, clock.instant().plus(config.ttl())));
        evictLeastRecentlyUsedIfFull();
    }

    private void evictLeastRecentlyUsedIfFull() {
        while (entries.size() > config.maxEntries()) {
            String oldestKey = entries.keySet().iterator().next();
            entries.remove(oldestKey);
        }
    }

    private record Entry(AnswerResponse response, Instant expiresAt) {
    }
}

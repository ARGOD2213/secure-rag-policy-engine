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
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

/**
 * Small in-process cache of answers, so repeated questions (the same FAQ asked by many employees)
 * cost one retrieval and one model call instead of many.
 *
 * <p><b>The key includes the caller's visible audiences.</b> Two users asking the same question
 * with different roles get different entries, so an HR user's cached answer can never be served
 * to an employee. The key is {@code normalized question | sorted audiences | topK}.
 *
 * <p>Entries expire after a TTL and the least recently used entry is evicted past
 * {@code maxEntries}. Any ingest or delete clears the cache after the transaction commits. A
 * generation counter closes the race where a request that started before the change would put
 * a stale answer back after the clear.
 *
 * <p>This is per instance. With several instances the same key scheme would go into Redis, with
 * the TTL as the key expiry and a corpus version in the key instead of the in-memory counter.
 */
@Component
public class AnswerCache {

    private static final Logger log = LoggerFactory.getLogger(AnswerCache.class);

    private final AppProperties.AnswerCache config;
    private final Clock clock;
    private final AtomicLong generation = new AtomicLong();
    private final Map<String, Entry> entries;

    @Autowired
    public AnswerCache(AppProperties properties) {
        this(properties, Clock.systemUTC());
    }

    AnswerCache(AppProperties properties, Clock clock) {
        this.config = properties.cache();
        this.clock = clock;
        int max = config.maxEntries();
        this.entries = new LinkedHashMap<>(16, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, Entry> eldest) {
                return size() > max;
            }
        };
    }

    /** Returns the cached answer for this key, or computes, stores and returns it. */
    public AnswerResponse get(String question, int topK, Set<Audience> visible, Supplier<AnswerResponse> loader) {
        if (!config.enabled()) {
            return loader.get();
        }
        String key = key(question, topK, visible);
        Optional<AnswerResponse> hit = lookup(key);
        if (hit.isPresent()) {
            return hit.get();
        }
        long startedAt = generation.get();
        AnswerResponse fresh = loader.get();
        // Answers with security or quality warnings are not reused: they are rare and worth recomputing.
        if (fresh.warnings().isEmpty()) {
            store(key, fresh, startedAt);
        }
        return fresh;
    }

    @TransactionalEventListener(fallbackExecution = true)
    public void onCorpusChanged(CorpusChangedEvent event) {
        clear();
        log.debug("Answer cache cleared after {} of {}", event.change(), event.documentId());
    }

    public synchronized void clear() {
        generation.incrementAndGet();
        entries.clear();
    }

    synchronized int size() {
        return entries.size();
    }

    static String key(String question, int topK, Set<Audience> visible) {
        String normalized = question.strip().toLowerCase(Locale.ROOT).replaceAll("\\s+", " ");
        return normalized + '|' + new TreeSet<>(visible) + '|' + topK;
    }

    private synchronized Optional<AnswerResponse> lookup(String key) {
        Entry entry = entries.get(key);
        if (entry == null) {
            return Optional.empty();
        }
        if (entry.expiresAt().isBefore(clock.instant())) {
            entries.remove(key);
            return Optional.empty();
        }
        return Optional.of(entry.response());
    }

    private synchronized void store(String key, AnswerResponse response, long startedAt) {
        if (generation.get() == startedAt) {
            entries.put(key, new Entry(response, clock.instant().plus(config.ttl())));
        }
    }

    private record Entry(AnswerResponse response, Instant expiresAt) {
    }
}

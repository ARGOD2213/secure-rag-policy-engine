package io.github.argod2213.policyrag.document;

import java.util.UUID;

/** Published after a document is ingested, replaced or deleted, so caches over the corpus can be dropped. */
public record CorpusChangedEvent(UUID documentId, Change change) {

    public enum Change { INGESTED, REPLACED, DELETED }
}

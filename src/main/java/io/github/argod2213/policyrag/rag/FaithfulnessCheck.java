package io.github.argod2213.policyrag.rag;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Cheap, deterministic post-check of a grounded answer: is every sentence backed by at least one
 * of the chunks it cites?
 *
 * <p>Rule, per answer sentence (inline {@code [Sx]} markers removed first):
 * <pre>
 *   sentenceTerms = key terms of the sentence (see {@link KeyTerms})
 *   support(chunk) = sentenceTerms found in the chunk / sentenceTerms          (0..1)
 *   supported      = support(chunk) >= minTermOverlap for at least one cited chunk
 *   faithfulness   = supported sentences / checked sentences                   (0..1)
 * </pre>
 * Sentences with no key terms at all ("Yes.") are not checked: there is nothing to compare.
 * Example with {@code minTermOverlap = 0.5}: the sentence "Employees may work remotely 3 days."
 * has the terms {employee, work, remotely, 3, day}; a cited chunk that contains 4 of them supports it.
 *
 * <p>Why so simple: an LLM judge would cost a second model call per answer and is not
 * deterministic. Word overlap catches the common failure (a sentence that adds facts no cited source
 * contains) for free. Limit: it checks words, not meaning, so a sentence that reuses the source's
 * words but reverses their meaning ("may not" vs "may") still passes.
 */
final class FaithfulnessCheck {

    private static final Pattern INLINE_CITATION = Pattern.compile("\\[\\s*S\\d+(?:\\s*,\\s*S\\d+)*\\s*]");
    private static final Pattern SENTENCE_END = Pattern.compile("(?<=[.!?])\\s+|\\n+");

    private FaithfulnessCheck() {
    }

    /**
     * @param answer         the answer text shown to the user
     * @param citedChunks    the chunks the answer cites (after citation verification)
     * @param minTermOverlap share of a sentence's key terms a chunk must contain to support it
     */
    static Result check(String answer, List<RetrievedChunk> citedChunks, double minTermOverlap) {
        List<Set<String>> chunkTerms = new ArrayList<>();
        for (RetrievedChunk chunk : citedChunks) {
            chunkTerms.add(KeyTerms.of(chunk.text()));
        }

        String withoutMarkers = INLINE_CITATION.matcher(answer == null ? "" : answer).replaceAll(" ");
        int checked = 0;
        int unsupported = 0;
        for (String sentence : SENTENCE_END.split(withoutMarkers)) {
            Set<String> sentenceTerms = KeyTerms.of(sentence);
            if (sentenceTerms.isEmpty()) {
                continue;
            }
            checked++;
            if (!isSupported(sentenceTerms, chunkTerms, minTermOverlap)) {
                unsupported++;
            }
        }

        double score = 1.0;
        if (checked > 0) {
            score = (double) (checked - unsupported) / checked;
        }
        return new Result(Math.round(score * 1000.0) / 1000.0, unsupported);
    }

    private static boolean isSupported(Set<String> sentenceTerms, List<Set<String>> chunkTerms, double minTermOverlap) {
        for (Set<String> terms : chunkTerms) {
            if (KeyTerms.overlap(sentenceTerms, terms) >= minTermOverlap) {
                return true;
            }
        }
        return false;
    }

    /**
     * @param score                share of checked sentences backed by a cited chunk (0..1)
     * @param unsupportedSentences how many sentences no cited chunk backs
     */
    record Result(double score, int unsupportedSentences) {
    }
}

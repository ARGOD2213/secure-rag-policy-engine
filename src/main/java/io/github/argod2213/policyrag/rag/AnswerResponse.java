package io.github.argod2213.policyrag.rag;

import java.util.List;

/**
 * API response for {@code POST /api/ask}.
 *
 * @param warnings             security notes for this answer, for example that instruction-like text
 *                             was removed from a source before it reached the model. Empty normally.
 * @param faithfulness         share (0..1) of answer sentences backed by a cited chunk, from
 *                             {@link FaithfulnessCheck}; {@code null} when there is no grounded answer
 *                             to check (not found, blocked, withheld)
 * @param unsupportedSentences answer sentences that no cited chunk backs (0 when not checked)
 */
public record AnswerResponse(String question,
                             String answer,
                             boolean grounded,
                             LlmAnswer.Confidence confidence,
                             List<Citation> citations,
                             int retrievedChunks,
                             List<String> warnings,
                             Double faithfulness,
                             int unsupportedSentences) {

    public AnswerResponse {
        citations = citations == null ? List.of() : List.copyOf(citations);
        warnings = warnings == null ? List.of() : List.copyOf(warnings);
    }

    /** An answer without a faithfulness result (not found, blocked, withheld). */
    public AnswerResponse(String question, String answer, boolean grounded, LlmAnswer.Confidence confidence,
                          List<Citation> citations, int retrievedChunks, List<String> warnings) {
        this(question, answer, grounded, confidence, citations, retrievedChunks, warnings, null, 0);
    }

    static AnswerResponse notFound(String question, int retrievedChunks, List<String> warnings) {
        return new AnswerResponse(question, AnswerService.NO_CONTEXT_ANSWER, false, LlmAnswer.Confidence.LOW,
                List.of(), retrievedChunks, warnings);
    }

    public record Citation(String sourceId,
                           String documentId,
                           String title,
                           int chunkIndex,
                           double score,
                           String snippet) {
    }
}

package io.github.argod2213.policyrag.rag;

import java.util.List;

/**
 * API response for {@code POST /api/ask}.
 *
 * @param warnings security notes for this answer, for example that instruction-like text was
 *                 removed from a source before it reached the model. Empty in the normal case.
 */
public record AnswerResponse(String question,
                             String answer,
                             boolean grounded,
                             LlmAnswer.Confidence confidence,
                             List<Citation> citations,
                             int retrievedChunks,
                             List<String> warnings) {

    public AnswerResponse {
        citations = citations == null ? List.of() : List.copyOf(citations);
        warnings = warnings == null ? List.of() : List.copyOf(warnings);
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

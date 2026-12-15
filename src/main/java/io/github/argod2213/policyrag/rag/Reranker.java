package io.github.argod2213.policyrag.rag;

import org.springframework.ai.document.Document;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * Second-pass ordering of the retrieval candidates, after {@link HybridRanker} (or plain vector
 * search when hybrid search is off). It takes more candidates than needed (for example 20) and keeps
 * the best {@code topK}.
 *
 * <p>Formula, for the candidate at position {@code p} (0 = best) in a list of {@code n}:
 * <pre>
 *   rankScore    = (n - p) / n                       1.0 for the first, 1/n for the last
 *   termOverlap  = question key terms found in chunk / question key terms     (0..1)
 *   finalScore   = (1 - w) * rankScore + w * termOverlap                       w = lexical weight
 * </pre>
 * Example with n = 4 and w = 0.5: the 1st candidate covers 1 of 3 question terms
 * ({@code 0.5 * 1.0 + 0.5 * 0.33 = 0.67}); the 3rd covers all 3 ({@code 0.5 * 0.5 + 0.5 * 1.0 = 0.75}),
 * so the 3rd moves to the top.
 *
 * <p>Why this and not a cross-encoder or LLM re-ranker: it costs no model call and no extra
 * dependency, it is deterministic, and every score can be explained by hand. It only uses positions
 * from the first pass, so cosine similarity and full-text rank never need to share a scale (same idea
 * as RRF). Limit: it matches words, not meaning, so the weight stays at 0.5 and the first-pass order
 * still counts for half.
 */
final class Reranker {

    private Reranker() {
    }

    /**
     * @param question      the user's question
     * @param candidates    first-pass results, best first
     * @param lexicalWeight {@code w} in the formula, 0..1 (0 keeps the first-pass order)
     * @param topK          how many chunks to keep
     * @return at most {@code topK} chunks, best final score first
     */
    static List<Document> rerank(String question, List<Document> candidates, double lexicalWeight, int topK) {
        Set<String> questionTerms = KeyTerms.of(question);
        int count = candidates.size();

        List<ScoredDocument> scored = new ArrayList<>(count);
        for (int position = 0; position < count; position++) {
            Document candidate = candidates.get(position);
            double rankScore = (double) (count - position) / count;
            double termOverlap = KeyTerms.overlap(questionTerms, KeyTerms.of(candidate.getText()));
            double finalScore = (1 - lexicalWeight) * rankScore + lexicalWeight * termOverlap;
            scored.add(new ScoredDocument(candidate, finalScore));
        }

        // List.sort is stable: on equal scores the first-pass order wins.
        scored.sort((first, second) -> Double.compare(second.score(), first.score()));

        List<Document> result = new ArrayList<>();
        for (ScoredDocument candidate : scored) {
            if (result.size() == topK) {
                break;
            }
            result.add(candidate.document());
        }
        return result;
    }

    private record ScoredDocument(Document document, double score) {
    }
}

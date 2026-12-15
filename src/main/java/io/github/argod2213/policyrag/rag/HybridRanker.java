package io.github.argod2213.policyrag.rag;

import org.springframework.ai.document.Document;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Merges the vector-search list and the keyword-search list into one ranked list using
 * Reciprocal Rank Fusion (RRF).
 *
 * <p>Formula: for every chunk, {@code score = sum over both lists of 1 / (k + rank)}, where rank
 * starts at 1. Example with k = 60: a chunk that is 1st in the vector list and 3rd in the keyword
 * list scores {@code 1/61 + 1/63}; a chunk found only by vector search at rank 1 scores
 * {@code 1/61}. So a chunk found by both searches beats a chunk found by only one.
 *
 * <p>Why RRF and not "add the scores": cosine similarity (0..1) and PostgreSQL {@code ts_rank} are on
 * different scales. RRF only looks at positions, so no score normalization is needed. {@code k}
 * (60 is the usual value) damps how much the very top positions dominate.
 */
final class HybridRanker {

    private HybridRanker() {
    }

    /**
     * @param vectorHits  results of the pgvector search, best first
     * @param keywordHits results of the full-text search, best first
     * @param k           RRF damping constant
     * @param topK        how many chunks to return
     * @return at most {@code topK} chunks, best fused score first
     */
    static List<Document> fuse(List<Document> vectorHits, List<Document> keywordHits, int k, int topK) {
        // Insertion-ordered map: chunks seen in the vector list come first, then new keyword-only chunks.
        Map<String, FusedHit> hitsById = new LinkedHashMap<>();
        addRankScores(vectorHits, k, hitsById);
        addRankScores(keywordHits, k, hitsById);

        List<FusedHit> ranked = new ArrayList<>(hitsById.values());
        // List.sort is stable: on equal scores the vector order wins, then the keyword order.
        ranked.sort((first, second) -> Double.compare(second.score, first.score));

        List<Document> result = new ArrayList<>();
        for (FusedHit hit : ranked) {
            if (result.size() == topK) {
                break;
            }
            result.add(hit.document);
        }
        return result;
    }

    private static void addRankScores(List<Document> hits, int k, Map<String, FusedHit> hitsById) {
        for (int index = 0; index < hits.size(); index++) {
            Document document = hits.get(index);
            int rank = index + 1;
            double rankScore = 1.0 / (k + rank);

            FusedHit existing = hitsById.get(document.getId());
            if (existing == null) {
                // First time we see this chunk. The vector list is added first, so when a chunk is in
                // both lists we keep the vector copy: it carries the cosine similarity score.
                hitsById.put(document.getId(), new FusedHit(document, rankScore));
            } else {
                existing.score = existing.score + rankScore;
            }
        }
    }

    /** One chunk and its running RRF score. */
    private static final class FusedHit {
        private final Document document;
        private double score;

        private FusedHit(Document document, double score) {
            this.document = document;
            this.score = score;
        }
    }
}

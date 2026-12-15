package io.github.argod2213.policyrag.rag;

import org.springframework.ai.document.Document;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Reciprocal Rank Fusion: {@code score(d) = sum over lists of 1 / (k + rank(d))}.
 *
 * <p>RRF only uses positions, so it can merge cosine similarities and full-text ranks without
 * normalizing two incompatible score scales. {@code k} (60 is the usual value) damps the advantage
 * of the very top positions. A chunk found by both searches beats one found by only one.
 */
final class HybridRanker {

    private HybridRanker() {
    }

    static List<Document> fuse(List<Document> vectorHits, List<Document> keywordHits, int k, int topK) {
        Map<String, Double> scores = new LinkedHashMap<>();
        Map<String, Document> docs = new LinkedHashMap<>();
        accumulate(vectorHits, k, scores, docs);
        accumulate(keywordHits, k, scores, docs);
        List<String> ids = new ArrayList<>(scores.keySet());
        // Stable sort: ties keep vector order first, then keyword order.
        ids.sort(Comparator.comparingDouble((String id) -> scores.get(id)).reversed());
        return ids.stream().limit(topK).map(docs::get).toList();
    }

    private static void accumulate(List<Document> hits, int k, Map<String, Double> scores, Map<String, Document> docs) {
        for (int rank = 0; rank < hits.size(); rank++) {
            Document d = hits.get(rank);
            scores.merge(d.getId(), 1.0 / (k + rank + 1), Double::sum);
            // Prefer the vector-store copy: it carries the cosine similarity score.
            docs.putIfAbsent(d.getId(), d);
        }
    }
}

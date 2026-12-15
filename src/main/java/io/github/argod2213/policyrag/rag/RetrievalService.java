package io.github.argod2213.policyrag.rag;

import io.github.argod2213.policyrag.access.AccessPolicy;
import io.github.argod2213.policyrag.access.Audience;
import io.github.argod2213.policyrag.config.AppProperties;
import io.github.argod2213.policyrag.document.DocumentIngestionService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Role-aware hybrid retrieval.
 * <ol>
 *   <li>Vector search in pgvector (cosine similarity, HNSW index) with {@code audience IN (...)} in SQL.</li>
 *   <li>Keyword search in PostgreSQL full-text ({@link KeywordSearch}) with the same audience filter.</li>
 *   <li>Merge both lists with Reciprocal Rank Fusion ({@link HybridRanker}).</li>
 *   <li>Re-rank the candidates by question-term overlap and keep topK ({@link Reranker}).</li>
 *   <li>Re-check every chunk's audience in Java (defense in depth) and label it S1, S2, ...</li>
 * </ol>
 * Because the filter runs inside both SQL queries, restricted chunks never even reach the
 * application, let alone the model.
 */
@Service
public class RetrievalService {

    private static final Logger log = LoggerFactory.getLogger(RetrievalService.class);

    private final VectorStore vectorStore;
    private final KeywordSearch keywordSearch;
    private final AccessPolicy accessPolicy;
    private final AppProperties.Rag config;

    public RetrievalService(VectorStore vectorStore, KeywordSearch keywordSearch, AccessPolicy accessPolicy,
                            AppProperties properties) {
        this.vectorStore = vectorStore;
        this.keywordSearch = keywordSearch;
        this.accessPolicy = accessPolicy;
        this.config = properties.rag();
    }

    public List<RetrievedChunk> retrieve(String question, Integer requestedTopK, Set<Audience> visible) {
        int topK = effectiveTopK(requestedTopK);

        int candidates = candidateCount(topK);

        SearchRequest vectorRequest = SearchRequest.builder()
                .query(question)
                .topK(candidates)
                .similarityThreshold(config.similarityThreshold())
                // PgVectorStore adds this to the WHERE clause of its SQL query as a JSON-path condition,
                // e.g. metadata::jsonb @@ '$.audience == "PUBLIC" || $.audience == "EMPLOYEE"'.
                .filterExpression(accessPolicy.filterFor(visible))
                .build();
        List<Document> hits = vectorStore.similaritySearch(vectorRequest);

        boolean rerank = config.rerank().enabled();
        if (config.hybridSearch()) {
            List<Document> keywordHits = keywordSearch.search(question, visible, candidates);
            // With re-ranking on, RRF keeps all candidates and the re-ranker picks the final topK.
            int keepAfterFusion = topK;
            if (rerank) {
                keepAfterFusion = candidates;
            }
            hits = HybridRanker.fuse(hits, keywordHits, config.rrfK(), keepAfterFusion);
        }
        if (rerank) {
            hits = Reranker.rerank(question, hits, config.rerank().lexicalWeight(), topK);
        }

        List<RetrievedChunk> chunks = new ArrayList<>(hits.size());
        for (Document hit : hits) {
            if (!accessPolicy.canSee(hit, visible)) {
                // Should be impossible given the SQL filter. If it ever happens, fail closed and log loudly.
                log.error("Access filter bypass detected for chunk {} - dropping it", hit.getId());
                continue;
            }
            String sourceId = "S" + (chunks.size() + 1);
            chunks.add(toRetrievedChunk(sourceId, hit));
        }
        return chunks;
    }

    /**
     * How many chunks each search fetches. Re-ranking on: {@code app.rag.rerank.candidates} (20),
     * so the re-ranker has a wider pool to choose from. Otherwise 2 x topK with hybrid search (RRF
     * picks the best topK), or exactly topK for plain vector search. Never fewer than topK.
     */
    int candidateCount(int topK) {
        if (config.rerank().enabled()) {
            return Math.max(config.rerank().candidates(), topK);
        }
        if (config.hybridSearch()) {
            return topK * 2;
        }
        return topK;
    }

    /** Requested topK, or the default when not given, never more than the configured maximum. */
    public int effectiveTopK(Integer requestedTopK) {
        int topK = config.topK();
        if (requestedTopK != null) {
            topK = requestedTopK;
        }
        return Math.min(topK, config.maxTopK());
    }

    /** Copies the chunk metadata written at ingestion time into a typed record. */
    private static RetrievedChunk toRetrievedChunk(String sourceId, Document hit) {
        Map<String, Object> metadata = hit.getMetadata();
        String documentId = String.valueOf(metadata.get(DocumentIngestionService.DOCUMENT_ID_KEY));
        String title = String.valueOf(metadata.get(DocumentIngestionService.TITLE_KEY));
        // Same lenient parsing as AccessPolicy.canSee(), which already accepted this chunk.
        Audience audience = Audience.parse(String.valueOf(metadata.get(AccessPolicy.AUDIENCE_KEY))).orElseThrow();
        int chunkIndex = toInt(metadata.get(DocumentIngestionService.CHUNK_INDEX_KEY));

        // Keyword-only hits have no cosine score; report 0.0 for them.
        double score = 0.0;
        if (hit.getScore() != null) {
            score = hit.getScore();
        }
        return new RetrievedChunk(sourceId, documentId, title, audience, chunkIndex, hit.getText(), score);
    }

    /** Metadata is stored as JSON, so a number can come back as Integer, Long or String. */
    private static int toInt(Object value) {
        if (value instanceof Number number) {
            return number.intValue();
        }
        if (value == null) {
            return 0;
        }
        return Integer.parseInt(value.toString());
    }
}

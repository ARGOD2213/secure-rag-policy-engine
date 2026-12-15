package io.github.argod2213.policyrag.rag;

import io.github.argod2213.policyrag.access.AccessPolicy;
import io.github.argod2213.policyrag.access.Audience;
import io.github.argod2213.policyrag.config.AppProperties;
import io.github.argod2213.policyrag.support.TestProperties;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;

import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Unit test for the Java side of retrieval: the pgvector and full-text queries are mocked, so this
 * checks what RetrievalService does with their results (the SQL filter itself is proven in PolicyRagIT).
 */
class RetrievalServiceTest {

    private static final Set<Audience> EMPLOYEE = EnumSet.of(Audience.PUBLIC, Audience.EMPLOYEE);

    private final VectorStore vectorStore = mock(VectorStore.class);
    private final KeywordSearch keywordSearch = mock(KeywordSearch.class);
    private final AccessPolicy accessPolicy = new AccessPolicy();
    private final RetrievalService retrieval =
            new RetrievalService(vectorStore, keywordSearch, accessPolicy, TestProperties.defaults());

    @Test
    void sendsTheAudienceFilterAndTheRerankCandidateCountToThePgvectorQuery() {
        when(vectorStore.similaritySearch(any(SearchRequest.class))).thenReturn(List.of());
        when(keywordSearch.search(any(), any(), anyInt())).thenReturn(List.of());

        retrieval.retrieve("remote work", 3, EMPLOYEE);

        ArgumentCaptor<SearchRequest> request = ArgumentCaptor.forClass(SearchRequest.class);
        verify(vectorStore).similaritySearch(request.capture());
        assertThat(request.getValue().getFilterExpression()).isEqualTo(accessPolicy.filterFor(EMPLOYEE));
        assertThat(request.getValue().getTopK()).isEqualTo(20);   // re-rank on: 20 candidates, re-ranker keeps 3
        assertThat(request.getValue().getSimilarityThreshold()).isEqualTo(0.3);
        verify(keywordSearch).search("remote work", EMPLOYEE, 20);
    }

    @Test
    void withRerankOffHybridSearchFetchesTwiceTopKAndPlainVectorSearchExactlyTopK() {
        RetrievalService hybridOnly = new RetrievalService(vectorStore, keywordSearch, accessPolicy,
                withRag(true, new AppProperties.Rerank(false, 20, 0.5)));
        RetrievalService vectorOnly = new RetrievalService(vectorStore, keywordSearch, accessPolicy,
                withRag(false, new AppProperties.Rerank(false, 20, 0.5)));

        assertThat(hybridOnly.candidateCount(3)).isEqualTo(6);
        assertThat(vectorOnly.candidateCount(3)).isEqualTo(3);
        assertThat(retrieval.candidateCount(3)).isEqualTo(20);
        assertThat(retrieval.candidateCount(25)).isEqualTo(25);   // never fewer candidates than topK
    }

    @Test
    void rerankerMovesTheChunkThatCoversTheQuestionAboveHigherRankedNoise() {
        // Vector search ranks a loosely related chunk first; the chunk that names the question's terms is 3rd.
        when(vectorStore.similaritySearch(any(SearchRequest.class))).thenReturn(List.of(
                chunk("noise", "EMPLOYEE", 0.9, "Teams agree on a shared anchor day."),
                chunk("other", "EMPLOYEE", 0.8, "Laptops must be encrypted."),
                chunk("answer", "EMPLOYEE", 0.7, "The home office stipend is $500 for a desk or monitor.")));
        when(keywordSearch.search(any(), any(), anyInt())).thenReturn(List.of());

        List<RetrievedChunk> chunks = retrieval.retrieve("home office stipend amount", 2, EMPLOYEE);

        assertThat(chunks).extracting(RetrievedChunk::documentId).containsExactly("doc-answer", "doc-noise");
        assertThat(chunks).extracting(RetrievedChunk::sourceId).containsExactly("S1", "S2");
    }

    @Test
    void chunkOutsideTheCallersAudiencesIsDroppedEvenIfAQueryReturnsIt() {
        // Simulates a broken SQL filter: the store hands back an HR chunk to an employee.
        when(vectorStore.similaritySearch(any(SearchRequest.class)))
                .thenReturn(List.of(chunk("a", "EMPLOYEE", 0.9), chunk("b", "HR", 0.8), chunk("c", null, 0.7)));
        when(keywordSearch.search(any(), eq(EMPLOYEE), anyInt())).thenReturn(List.of());

        List<RetrievedChunk> chunks = retrieval.retrieve("salary", 5, EMPLOYEE);

        assertThat(chunks).extracting(RetrievedChunk::documentId).containsExactly("doc-a");
        assertThat(chunks).extracting(RetrievedChunk::sourceId).containsExactly("S1");
    }

    @Test
    void labelsChunksS1ToSnAndCopiesMetadataIntoTheRecord() {
        when(vectorStore.similaritySearch(any(SearchRequest.class)))
                .thenReturn(List.of(chunk("a", "EMPLOYEE", 0.9), chunk("b", "public", 0.8)));
        when(keywordSearch.search(any(), any(), anyInt())).thenReturn(List.of());

        List<RetrievedChunk> chunks = retrieval.retrieve("remote work", 5, EMPLOYEE);

        assertThat(chunks).extracting(RetrievedChunk::sourceId).containsExactly("S1", "S2");
        RetrievedChunk second = chunks.get(1);
        assertThat(second.audience()).isEqualTo(Audience.PUBLIC);   // stored lower case, still accepted
        assertThat(second.title()).isEqualTo("Title b");
        assertThat(second.chunkIndex()).isEqualTo(2);
        assertThat(second.score()).isEqualTo(0.8);
    }

    @Test
    void requestedTopKIsCappedAtTheConfiguredMaximum() {
        assertThat(retrieval.effectiveTopK(null)).isEqualTo(5);
        assertThat(retrieval.effectiveTopK(3)).isEqualTo(3);
        assertThat(retrieval.effectiveTopK(20)).isEqualTo(10);
    }

    private static AppProperties withRag(boolean hybrid, AppProperties.Rerank rerank) {
        AppProperties d = TestProperties.defaults();
        AppProperties.Rag rag = new AppProperties.Rag(5, 10, 0.3, 600, hybrid, 60, rerank, 0.5);
        return new AppProperties(d.security(), rag, d.ingestion(), d.seed(), d.guard(), d.rateLimit(), d.cache(),
                d.tokenBudget());
    }

    private static Document chunk(String id, String audience, double score) {
        return chunk(id, audience, score, "text " + id);
    }

    private static Document chunk(String id, String audience, double score, String text) {
        Map<String, Object> metadata = new HashMap<>();
        metadata.put("document_id", "doc-" + id);
        metadata.put("title", "Title " + id);
        metadata.put("chunk_index", "2");
        if (audience != null) {
            metadata.put(AccessPolicy.AUDIENCE_KEY, audience);
        }
        return Document.builder().id(id).text(text).metadata(metadata).score(score).build();
    }
}

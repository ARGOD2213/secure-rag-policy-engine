package io.github.argod2213.policyrag.document;

import io.github.argod2213.policyrag.access.Audience;
import io.github.argod2213.policyrag.config.AppProperties;
import io.github.argod2213.policyrag.support.TestProperties;
import org.junit.jupiter.api.Test;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.context.ApplicationEventPublisher;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/** Chunk overlap in DocumentIngestionService.chunk() / addOverlap(). */
class DocumentChunkingTest {

    @Test
    void eachChunkAfterTheFirstStartsWithTheLastWordsOfThePreviousOne() {
        List<String> pieces = List.of("a b c d", "e f", "g h i");

        assertThat(DocumentIngestionService.addOverlap(pieces, 2))
                .containsExactly("a b c d", "c d\ne f", "e f\ng h i");   // taken from the original pieces, no stacking
    }

    @Test
    void zeroOverlapOrASingleChunkLeavesThePiecesUnchanged() {
        assertThat(DocumentIngestionService.addOverlap(List.of("a b", "c d"), 0)).containsExactly("a b", "c d");
        assertThat(DocumentIngestionService.addOverlap(List.of("a b"), 5)).containsExactly("a b");
        // A previous chunk shorter than the overlap is repeated whole.
        assertThat(DocumentIngestionService.addOverlap(List.of("a b", "c"), 5)).containsExactly("a b", "a b\nc");
    }

    @Test
    void longDocumentIsSplitIntoOverlappingChunksWithTheSameMetadataAsBefore() {
        DocumentIngestionService service = serviceWith(new AppProperties.Ingestion(50, 50, 10, 5));
        StringBuilder text = new StringBuilder();
        for (int sentence = 1; sentence <= 30; sentence++) {
            text.append("Rule number ").append(sentence).append(" says employees must follow step ").append(sentence).append(". ");
        }

        List<Document> chunks = service.chunk(UUID.randomUUID(), command(), text.toString());

        assertThat(chunks).hasSizeGreaterThan(2);
        for (int index = 1; index < chunks.size(); index++) {
            String previous = chunks.get(index - 1).getText();
            String overlap = chunks.get(index).getText().split("\n", 2)[0];
            assertThat(overlap.split(" ")).hasSize(5);
            assertThat(previous.strip()).endsWith(overlap);
            assertThat(chunks.get(index).getMetadata()).containsEntry(DocumentIngestionService.CHUNK_INDEX_KEY, index);
        }
        assertThat(chunks.get(0).getMetadata()).containsEntry("audience", "EMPLOYEE");
    }

    @Test
    void shortDocumentStaysOneChunkSoTheSeedCorpusIsUnchanged() {
        DocumentIngestionService service = serviceWith(TestProperties.defaults().ingestion());

        List<Document> chunks = service.chunk(UUID.randomUUID(), command(),
                "# Remote Work Policy\n\nEmployees may work remotely up to 3 days per week.");

        assertThat(chunks).hasSize(1);
        assertThat(chunks.get(0).getText()).startsWith("# Remote Work Policy");
    }

    private static DocumentIngestionService serviceWith(AppProperties.Ingestion ingestion) {
        AppProperties d = TestProperties.defaults();
        AppProperties props = new AppProperties(d.security(), d.rag(), ingestion, d.seed(), d.guard(), d.rateLimit(),
                d.cache(), d.tokenBudget());
        return new DocumentIngestionService(mock(VectorStore.class), mock(PolicyDocumentRepository.class),
                mock(ApplicationEventPublisher.class), props);
    }

    private static DocumentIngestionService.IngestCommand command() {
        return new DocumentIngestionService.IngestCommand("Rules", Audience.EMPLOYEE, "rules.md", "text/markdown",
                "x".getBytes(StandardCharsets.UTF_8), "test");
    }
}

package io.github.argod2213.policyrag.document;

import io.github.argod2213.policyrag.access.AccessPolicy;
import io.github.argod2213.policyrag.access.Audience;
import io.github.argod2213.policyrag.config.AppProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.document.Document;
import org.springframework.ai.reader.tika.TikaDocumentReader;
import org.springframework.ai.transformer.splitter.TokenTextSplitter;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.ai.vectorstore.filter.FilterExpressionBuilder;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Ingestion pipeline: extract text -> normalize -> token-aware chunking -> embed + store in pgvector.
 *
 * <p>Every chunk is stamped with {@code document_id}, {@code title}, {@code audience} and
 * {@code chunk_index} metadata so retrieval can filter by audience and answers can cite sources.
 */
@Service
public class DocumentIngestionService {

    public static final String DOCUMENT_ID_KEY = "document_id";
    public static final String TITLE_KEY = "title";
    public static final String CHUNK_INDEX_KEY = "chunk_index";
    public static final String SOURCE_KEY = "source";

    private static final Set<String> PLAIN_TEXT_TYPES = Set.of("text/plain", "text/markdown", "text/x-markdown");
    private static final Logger log = LoggerFactory.getLogger(DocumentIngestionService.class);

    private final VectorStore vectorStore;
    private final PolicyDocumentRepository repository;
    private final TokenTextSplitter splitter;
    private final ApplicationEventPublisher events;

    public DocumentIngestionService(VectorStore vectorStore, PolicyDocumentRepository repository,
                                    ApplicationEventPublisher events, AppProperties properties) {
        this.vectorStore = vectorStore;
        this.repository = repository;
        this.events = events;
        AppProperties.Ingestion cfg = properties.ingestion();
        // Chunks of about 350 tokens (app.ingestion.chunk-size-tokens). Once a chunk has at least
        // minChunkSizeChars characters, the splitter cuts at the next sentence end so a rule is not
        // split mid-sentence. This splitter has no overlap between chunks.
        this.splitter = TokenTextSplitter.builder()
                .withChunkSize(cfg.chunkSizeTokens())
                .withMinChunkSizeChars(cfg.minChunkSizeChars())
                .withMinChunkLengthToEmbed(cfg.minChunkLengthToEmbed())
                .withMaxNumChunks(10_000)
                .withKeepSeparator(true)
                .build();
    }

    /**
     * Extracts, chunks, records and embeds a document in one transaction.
     *
     * <p>The catalogue row is inserted <i>before</i> the (slow, paid) embedding call. Its unique
     * content hash makes a concurrent upload of the same file wait on the first transaction and then
     * fail with 409, instead of both uploads embedding and storing duplicate chunks. If embedding
     * fails, the row and any chunks roll back together, so the catalogue never lists a document
     * without vectors. The trade-off is that a database connection is held during the embedding call.
     */
    @Transactional
    public PolicyDocument ingest(IngestCommand command) {
        // 1. Duplicate check (fast path). Same bytes -> same SHA-256 -> 409 with the existing id.
        String sha = sha256(command.content());
        Optional<PolicyDocument> existing = repository.findBySha256(sha);
        if (existing.isPresent()) {
            throw new DuplicateDocumentException(existing.get().id());
        }

        // 2. Extract and clean the text.
        String text = normalize(extractText(command));
        if (text.isBlank()) {
            throw new IllegalArgumentException("Document contains no extractable text");
        }

        // 3. Split into chunks, each stamped with document id, title, audience and chunk index.
        UUID documentId = UUID.randomUUID();
        List<Document> chunks = chunk(documentId, command, text);
        PolicyDocument doc = new PolicyDocument(documentId, command.title(), command.audience(), command.sourceName(),
                command.contentType(), sha, chunks.size(), command.createdBy(), Instant.now());
        // 4. Insert the catalogue row BEFORE embedding. If another upload of the same file is in
        //    flight, this insert waits on the unique index (policy_document_sha_unique) until that
        //    transaction ends, then fails with a duplicate key -> 409. The check in step 1 alone is
        //    not enough: two requests can both pass it before either has inserted.
        try {
            repository.insert(doc);
        } catch (DuplicateKeyException e) {
            throw new DuplicateDocumentException(null);
        }

        // 5. Embed every chunk (model call) and insert into vector_store, in the same transaction.
        //    If this throws, the catalogue row rolls back too.
        vectorStore.add(chunks);

        // 6. Tell the answer cache to clear itself once this transaction has committed.
        events.publishEvent(new CorpusChangedEvent(documentId, CorpusChangedEvent.Change.INGESTED));
        log.info("Ingested '{}' ({}) as {} chunks for audience {}", doc.title(), documentId, chunks.size(), doc.audience());
        return doc;
    }

    /** Deletes the chunks and the catalogue row in one transaction: either both go or neither does. */
    @Transactional
    public void delete(UUID documentId) {
        Optional<PolicyDocument> found = repository.findById(documentId);
        if (found.isEmpty()) {
            throw new DocumentNotFoundException(documentId);
        }
        PolicyDocument doc = found.get();
        vectorStore.delete(new FilterExpressionBuilder().eq(DOCUMENT_ID_KEY, doc.id().toString()).build());
        repository.deleteById(doc.id());
        events.publishEvent(new CorpusChangedEvent(doc.id(), CorpusChangedEvent.Change.DELETED));
    }

    List<Document> chunk(UUID documentId, IngestCommand command, String text) {
        List<Document> pieces = splitter.apply(List.of(new Document(text)));
        List<Document> chunks = new ArrayList<>(pieces.size());
        for (int chunkIndex = 0; chunkIndex < pieces.size(); chunkIndex++) {
            // This metadata is what retrieval filters on (audience) and what citations show (title, index).
            Map<String, Object> metadata = Map.of(
                    DOCUMENT_ID_KEY, documentId.toString(),
                    TITLE_KEY, command.title(),
                    AccessPolicy.AUDIENCE_KEY, command.audience().name(),
                    CHUNK_INDEX_KEY, chunkIndex,
                    SOURCE_KEY, command.sourceName());
            chunks.add(new Document(pieces.get(chunkIndex).getText(), metadata));
        }
        return chunks;
    }

    private String extractText(IngestCommand command) {
        String contentType = "";
        if (command.contentType() != null) {
            contentType = command.contentType().toLowerCase(Locale.ROOT);
        }
        String fileName = command.sourceName();
        boolean isPlainText = PLAIN_TEXT_TYPES.contains(contentType) || fileName.endsWith(".md") || fileName.endsWith(".txt");
        if (isPlainText) {
            return new String(command.content(), StandardCharsets.UTF_8);
        }

        // PDF, DOCX, HTML, ... via Apache Tika. Tika uses the file name as a hint for the format.
        ByteArrayResource resource = new ByteArrayResource(command.content()) {
            @Override
            public String getFilename() {
                return fileName;
            }
        };
        StringBuilder text = new StringBuilder();
        for (Document page : new TikaDocumentReader(resource).get()) {
            text.append(page.getText()).append('\n');
        }
        return text.toString();
    }

    /**
     * Cleans extracted text so chunks and embeddings are not wasted on layout noise:
     * Windows line endings become \n, tabs and form feeds become spaces, repeated spaces collapse,
     * and more than one blank line becomes a single blank line (paragraph breaks are kept).
     */
    static String normalize(String text) {
        String result = text.replace("\r\n", "\n");
        result = result.replaceAll("[\\t\\x0B\\f]+", " ");
        result = result.replaceAll(" {2,}", " ");
        result = result.replaceAll("\n{3,}", "\n\n");
        return result.strip();
    }

    static String sha256(byte[] content) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    public record IngestCommand(String title, Audience audience, String sourceName, String contentType,
                                byte[] content, String createdBy) {
    }
}

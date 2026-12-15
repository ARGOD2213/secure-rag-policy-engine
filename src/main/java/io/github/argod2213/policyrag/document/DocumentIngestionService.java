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
import java.util.Arrays;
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
    private final int overlapWords;
    private final ApplicationEventPublisher events;

    public DocumentIngestionService(VectorStore vectorStore, PolicyDocumentRepository repository,
                                    ApplicationEventPublisher events, AppProperties properties) {
        this.vectorStore = vectorStore;
        this.repository = repository;
        this.events = events;
        AppProperties.Ingestion cfg = properties.ingestion();
        // Chunks of about 350 tokens (app.ingestion.chunk-size-tokens). Once a chunk has at least
        // minChunkSizeChars characters, the splitter cuts at the next sentence end so a rule is not
        // split mid-sentence. The splitter itself has no overlap; chunk() adds it (addOverlap()).
        this.splitter = TokenTextSplitter.builder()
                .withChunkSize(cfg.chunkSizeTokens())
                .withMinChunkSizeChars(cfg.minChunkSizeChars())
                .withMinChunkLengthToEmbed(cfg.minChunkLengthToEmbed())
                .withMaxNumChunks(10_000)
                .withKeepSeparator(true)
                .build();
        this.overlapWords = cfg.chunkOverlapWords();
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

    /**
     * Replaces the content of an existing document, keeping its id (so links and audit rows that
     * point at it stay valid).
     *
     * <p>Order inside one transaction: lock the row, extract and chunk the new text, delete the old
     * chunks, embed and insert the new chunks, update the row. If anything fails (bad file, model
     * down while embedding, duplicate content), everything rolls back and the old version stays
     * searchable: readers never see a document with no chunks or with old and new chunks mixed.
     *
     * <p>Concurrency: {@code findByIdForUpdate} locks the row, so two replaces of the same document
     * run one after the other. Duplicates: new content that equals another document gives 409;
     * the same content as this document's current version is a no-op (no re-embedding).
     */
    @Transactional
    public PolicyDocument replace(UUID documentId, IngestCommand command) {
        // 1. Lock the existing row (404 when it does not exist).
        Optional<PolicyDocument> found = repository.findByIdForUpdate(documentId);
        if (found.isEmpty()) {
            throw new DocumentNotFoundException(documentId);
        }
        PolicyDocument current = found.get();

        // 2. Duplicate checks on the new bytes.
        String sha = sha256(command.content());
        boolean sameContentAndMetadata = sha.equals(current.contentSha256())
                && command.title().equals(current.title())
                && command.audience() == current.audience();
        if (sameContentAndMetadata) {
            return current;   // nothing changed: do not pay for embedding again
        }
        Optional<PolicyDocument> other = repository.findBySha256(sha);
        if (other.isPresent() && !other.get().id().equals(documentId)) {
            throw new DuplicateDocumentException(other.get().id());
        }

        // 3. Extract and chunk BEFORE touching the old chunks, so a bad file changes nothing.
        String text = normalize(extractText(command));
        if (text.isBlank()) {
            throw new IllegalArgumentException("Document contains no extractable text");
        }
        List<Document> chunks = chunk(documentId, command, text);

        // 4. Swap the chunks: old ones out, new ones embedded and in. Same transaction as step 5.
        vectorStore.delete(new FilterExpressionBuilder().eq(DOCUMENT_ID_KEY, documentId.toString()).build());
        vectorStore.add(chunks);

        // 5. Update the catalogue row. The unique index still guards a concurrent upload of the same bytes.
        PolicyDocument updated = new PolicyDocument(documentId, command.title(), command.audience(),
                command.sourceName(), command.contentType(), sha, chunks.size(), current.createdBy(), current.createdAt());
        try {
            repository.updateContent(updated);
        } catch (DuplicateKeyException e) {
            throw new DuplicateDocumentException(null);
        }

        // 6. Clear the answer cache after commit (answers may quote the old version).
        events.publishEvent(new CorpusChangedEvent(documentId, CorpusChangedEvent.Change.REPLACED));
        log.info("Replaced '{}' ({}) with {} chunks for audience {}", updated.title(), documentId, chunks.size(),
                updated.audience());
        return updated;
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
        List<String> pieces = new ArrayList<>();
        for (Document piece : splitter.apply(List.of(new Document(text)))) {
            pieces.add(piece.getText());
        }
        pieces = addOverlap(pieces, overlapWords);

        List<Document> chunks = new ArrayList<>(pieces.size());
        for (int chunkIndex = 0; chunkIndex < pieces.size(); chunkIndex++) {
            // This metadata is what retrieval filters on (audience) and what citations show (title, index).
            Map<String, Object> metadata = Map.of(
                    DOCUMENT_ID_KEY, documentId.toString(),
                    TITLE_KEY, command.title(),
                    AccessPolicy.AUDIENCE_KEY, command.audience().name(),
                    CHUNK_INDEX_KEY, chunkIndex,
                    SOURCE_KEY, command.sourceName());
            chunks.add(new Document(pieces.get(chunkIndex), metadata));
        }
        return chunks;
    }

    /**
     * Chunk overlap: every chunk except the first starts with the last {@code overlapWords} words of
     * the chunk before it (taken from the original pieces, so overlap never stacks up).
     *
     * <p>Why: a rule that starts at the end of one chunk and finishes in the next is otherwise split
     * in two, and neither half embeds or reads well on its own. The repeated words give the second
     * chunk that context. Cost: a little more text to embed and store, and two neighbouring chunks
     * retrieved together repeat those words in the prompt. The chunk count does not change.
     *
     * <p>Example with {@code overlapWords = 2}: {@code ["a b c d", "e f"]} becomes
     * {@code ["a b c d", "c d
e f"]}.
     */
    static List<String> addOverlap(List<String> pieces, int overlapWords) {
        if (overlapWords <= 0 || pieces.size() < 2) {
            return pieces;
        }
        List<String> result = new ArrayList<>(pieces.size());
        result.add(pieces.get(0));
        for (int index = 1; index < pieces.size(); index++) {
            String previousTail = lastWords(pieces.get(index - 1), overlapWords);
            result.add(previousTail + "\n" + pieces.get(index));
        }
        return result;
    }

    /** The last {@code count} whitespace-separated words of {@code text} (all of it if shorter). */
    private static String lastWords(String text, int count) {
        String[] words = text.strip().split("\\s+");
        int start = Math.max(0, words.length - count);
        return String.join(" ", Arrays.copyOfRange(words, start, words.length));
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

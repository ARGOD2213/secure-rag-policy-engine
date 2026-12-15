package io.github.argod2213.policyrag.document;

import io.github.argod2213.policyrag.access.Audience;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Plain SQL access to the {@code policy_document} catalogue table (one row per uploaded document).
 * The chunks and embeddings live in Spring AI's {@code vector_store} table, not here.
 */
@Repository
public class PolicyDocumentRepository {

    private final JdbcClient jdbc;

    public PolicyDocumentRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Inserts the catalogue row. Throws {@code DuplicateKeyException} when a row with the same
     * {@code content_sha256} exists (unique constraint {@code policy_document_sha_unique}).
     */
    public void insert(PolicyDocument doc) {
        jdbc.sql("""
                        INSERT INTO policy_document
                            (id, title, audience, source_name, content_type, content_sha256, chunk_count, created_by, created_at)
                        VALUES (:id, :title, :audience, :sourceName, :contentType, :sha, :chunkCount, :createdBy, :createdAt)
                        """)
                .param("id", doc.id())
                .param("title", doc.title())
                .param("audience", doc.audience().name())
                .param("sourceName", doc.sourceName())
                .param("contentType", doc.contentType())
                .param("sha", doc.contentSha256())
                .param("chunkCount", doc.chunkCount())
                .param("createdBy", doc.createdBy())
                .param("createdAt", Timestamp.from(doc.createdAt()))
                .update();
    }

    public Optional<PolicyDocument> findById(UUID id) {
        return jdbc.sql("SELECT * FROM policy_document WHERE id = :id").param("id", id).query(this::mapRow).optional();
    }

    /**
     * Reads the row and locks it until the current transaction ends ({@code SELECT ... FOR UPDATE}).
     * Used by {@code DocumentIngestionService.replace}: a second replace (or delete) of the same
     * document waits here instead of mixing its chunks with the first one's.
     */
    public Optional<PolicyDocument> findByIdForUpdate(UUID id) {
        return jdbc.sql("SELECT * FROM policy_document WHERE id = :id FOR UPDATE").param("id", id)
                .query(this::mapRow).optional();
    }

    /**
     * Overwrites the content columns of an existing row (id, created_by and created_at stay).
     * Throws {@code DuplicateKeyException} when another row already has the new content hash.
     */
    public void updateContent(PolicyDocument doc) {
        jdbc.sql("""
                        UPDATE policy_document
                        SET title = :title, audience = :audience, source_name = :sourceName,
                            content_type = :contentType, content_sha256 = :sha, chunk_count = :chunkCount
                        WHERE id = :id
                        """)
                .param("id", doc.id())
                .param("title", doc.title())
                .param("audience", doc.audience().name())
                .param("sourceName", doc.sourceName())
                .param("contentType", doc.contentType())
                .param("sha", doc.contentSha256())
                .param("chunkCount", doc.chunkCount())
                .update();
    }

    public Optional<PolicyDocument> findBySha256(String sha) {
        return jdbc.sql("SELECT * FROM policy_document WHERE content_sha256 = :sha").param("sha", sha)
                .query(this::mapRow).optional();
    }

    public List<PolicyDocument> findByAudienceIn(Collection<Audience> audiences) {
        List<String> audienceNames = new ArrayList<>();
        for (Audience audience : audiences) {
            audienceNames.add(audience.name());
        }
        // Same audience rule as retrieval, applied in SQL: callers only list what they may read.
        return jdbc.sql("SELECT * FROM policy_document WHERE audience IN (:audiences) ORDER BY title")
                .param("audiences", audienceNames)
                .query(this::mapRow).list();
    }

    public long count() {
        return jdbc.sql("SELECT count(*) FROM policy_document").query(Long.class).single();
    }

    public void deleteById(UUID id) {
        jdbc.sql("DELETE FROM policy_document WHERE id = :id").param("id", id).update();
    }

    private PolicyDocument mapRow(ResultSet row, int rowNumber) throws SQLException {
        return new PolicyDocument(
                row.getObject("id", UUID.class),
                row.getString("title"),
                Audience.valueOf(row.getString("audience")),
                row.getString("source_name"),
                row.getString("content_type"),
                row.getString("content_sha256"),
                row.getInt("chunk_count"),
                row.getString("created_by"),
                row.getTimestamp("created_at").toInstant());
    }
}

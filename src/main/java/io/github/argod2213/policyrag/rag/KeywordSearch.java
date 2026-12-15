package io.github.argod2213.policyrag.rag;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.argod2213.policyrag.access.AccessPolicy;
import io.github.argod2213.policyrag.access.Audience;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.document.Document;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * PostgreSQL full-text search over the same chunks the vector store holds (the {@code vector_store}
 * table). This is the keyword half of hybrid retrieval.
 *
 * <p>Why both: embeddings are good at meaning ("work from home" ~ "remote work") but weak on exact
 * tokens such as form numbers, level codes ("L3"), acronyms and amounts. Full-text search is the
 * opposite.
 *
 * <p>{@code plainto_tsquery} joins the question's words with AND, so every meaningful term must be
 * in the chunk. That keeps keyword-only hits precise, which matters because they skip the vector
 * similarity threshold. The same {@code audience IN (...)} filter as the vector query is in the
 * SQL, so restricted chunks never leave the database on this path either.
 */
@Component
public class KeywordSearch {

    static final String RANK_KEY = "keyword_rank";

    private static final Logger log = LoggerFactory.getLogger(KeywordSearch.class);

    /** The table name is put into SQL text (it cannot be a bind parameter), so allow only safe names. */
    private static final Pattern SAFE_TABLE_NAME = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");

    private final JdbcClient jdbc;
    private final ObjectMapper mapper;
    private final String table;

    public KeywordSearch(JdbcClient jdbc, ObjectMapper mapper,
                         @Value("${spring.ai.vectorstore.pgvector.table-name:vector_store}") String table) {
        if (!SAFE_TABLE_NAME.matcher(table).matches()) {
            throw new IllegalArgumentException("Invalid vector table name: " + table);
        }
        this.jdbc = jdbc;
        this.mapper = mapper;
        this.table = table;
    }

    /**
     * @return at most {@code limit} chunks visible to the caller that contain every question term,
     *         best {@code ts_rank_cd} first
     */
    public List<Document> search(String question, Set<Audience> visible, int limit) {
        if (visible.isEmpty() || question == null || question.isBlank()) {
            return List.of();
        }

        List<String> audienceNames = new ArrayList<>();
        for (Audience audience : visible) {
            audienceNames.add(audience.name());
        }

        // The question and audiences are bind parameters (no SQL injection). Only the validated
        // table name and a constant key are formatted into the SQL text.
        String sql = """
                SELECT id::text AS id, content, metadata::text AS metadata,
                       ts_rank_cd(to_tsvector('english', content), plainto_tsquery('english', :q)) AS rank
                FROM %s
                WHERE metadata->>'%s' IN (:audiences)
                  AND to_tsvector('english', content) @@ plainto_tsquery('english', :q)
                ORDER BY rank DESC
                LIMIT :limit
                """.formatted(table, AccessPolicy.AUDIENCE_KEY);

        return jdbc.sql(sql)
                .param("q", question)
                .param("audiences", audienceNames)
                .param("limit", limit)
                .query(this::toDocument)
                .list();
    }

    /** Maps one SQL row to a Spring AI {@link Document}, keeping the full-text rank in its metadata. */
    private Document toDocument(ResultSet row, int rowNumber) throws SQLException {
        Map<String, Object> metadata = new HashMap<>(parseMetadata(row.getString("metadata")));
        metadata.put(RANK_KEY, row.getDouble("rank"));
        return Document.builder()
                .id(row.getString("id"))
                .text(row.getString("content"))
                .metadata(metadata)
                .build();
    }

    /**
     * GIN index for the full-text predicate, so the search does not scan every row. It is created
     * here, after startup, because Spring AI creates the {@code vector_store} table itself and
     * Flyway runs before that table exists.
     */
    @EventListener(ApplicationReadyEvent.class)
    public void ensureIndex() {
        String sql = "CREATE INDEX IF NOT EXISTS %s_content_fts_idx ON %s USING GIN (to_tsvector('english', content))"
                .formatted(table, table);
        try {
            jdbc.sql(sql).update();
        } catch (RuntimeException e) {
            // Search still works without the index, just slower; do not stop the application.
            log.warn("Could not create full-text index on {}: {}", table, e.getMessage());
        }
    }

    private Map<String, Object> parseMetadata(String json) {
        if (json == null) {
            return Map.of();
        }
        try {
            return mapper.readValue(json, new TypeReference<Map<String, Object>>() {
            });
        } catch (Exception e) {
            throw new IllegalStateException("Unreadable chunk metadata", e);
        }
    }
}

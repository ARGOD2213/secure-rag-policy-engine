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

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * PostgreSQL full-text search over the same chunks the vector store holds, used as the lexical half
 * of hybrid retrieval. Embeddings are good at meaning ("work from home" ~ "remote work") but weak on
 * exact tokens such as form numbers, level codes ("L3"), acronyms and amounts; full-text search is
 * the opposite.
 *
 * <p>The query uses {@code plainto_tsquery}, so every meaningful term of the question must appear in
 * the chunk. That keeps keyword-only hits precise, which matters because they are not subject to the
 * vector similarity threshold. The same {@code audience IN (...)} filter as the vector query is
 * applied in SQL, so restricted chunks never leave the database on this path either.
 */
@Component
public class KeywordSearch {

    static final String RANK_KEY = "keyword_rank";

    private static final Logger log = LoggerFactory.getLogger(KeywordSearch.class);
    private static final Pattern IDENTIFIER = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");

    private final JdbcClient jdbc;
    private final ObjectMapper mapper;
    private final String table;

    public KeywordSearch(JdbcClient jdbc, ObjectMapper mapper,
                         @Value("${spring.ai.vectorstore.pgvector.table-name:vector_store}") String table) {
        if (!IDENTIFIER.matcher(table).matches()) {
            throw new IllegalArgumentException("Invalid vector table name: " + table);
        }
        this.jdbc = jdbc;
        this.mapper = mapper;
        this.table = table;
    }

    public List<Document> search(String question, Set<Audience> visible, int limit) {
        if (visible.isEmpty() || question == null || question.isBlank()) {
            return List.of();
        }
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
                .param("audiences", visible.stream().map(Audience::name).toList())
                .param("limit", limit)
                .query((rs, i) -> {
                    Map<String, Object> metadata = new java.util.HashMap<>(parse(rs.getString("metadata")));
                    metadata.put(RANK_KEY, rs.getDouble("rank"));
                    return Document.builder()
                            .id(rs.getString("id"))
                            .text(rs.getString("content"))
                            .metadata(metadata)
                            .build();
                })
                .list();
    }

    /** GIN index for the full-text predicate. Created after the vector store has created its table. */
    @EventListener(ApplicationReadyEvent.class)
    public void ensureIndex() {
        try {
            jdbc.sql("CREATE INDEX IF NOT EXISTS %s_content_fts_idx ON %s USING GIN (to_tsvector('english', content))"
                    .formatted(table, table)).update();
        } catch (RuntimeException e) {
            log.warn("Could not create full-text index on {}: {}", table, e.getMessage());
        }
    }

    private Map<String, Object> parse(String json) {
        try {
            return json == null ? Map.of() : mapper.readValue(json, new TypeReference<>() {
            });
        } catch (Exception e) {
            throw new IllegalStateException("Unreadable chunk metadata", e);
        }
    }
}

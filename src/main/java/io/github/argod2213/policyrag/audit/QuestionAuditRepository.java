package io.github.argod2213.policyrag.audit;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.sql.Array;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** Plain SQL access to the {@code question_audit} table (V2__question_audit.sql). */
@Repository
public class QuestionAuditRepository {

    private final JdbcClient jdbc;

    public QuestionAuditRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public void insert(String username, String channel, String questionSha256, int questionLength,
                       String audiences, List<String> citedDocumentIds, boolean grounded, Instant askedAt) {
        // Postgres array literal, e.g. {id1,id2}; the ids come from our own catalogue, never from the model.
        String citedArray = "{" + String.join(",", citedDocumentIds) + "}";
        jdbc.sql("""
                        INSERT INTO question_audit
                            (username, channel, question_sha256, question_length, audiences, cited_document_ids, grounded, asked_at)
                        VALUES (:username, :channel, :sha, :length, :audiences, CAST(:cited AS UUID[]), :grounded, :askedAt)
                        """)
                .param("username", username)
                .param("channel", channel)
                .param("sha", questionSha256)
                .param("length", questionLength)
                .param("audiences", audiences)
                .param("cited", citedArray)
                .param("grounded", grounded)
                .param("askedAt", Timestamp.from(askedAt))
                .update();
    }

    /**
     * One page of audit rows, newest first. Both filters are optional (null = no filter):
     * {@code username} = rows of one user, {@code documentId} = rows whose answer cited that document.
     */
    public List<QuestionAuditEntry> findPage(String username, UUID documentId, int page, int size) {
        return jdbc.sql("""
                        SELECT * FROM question_audit
                        WHERE (CAST(:username AS VARCHAR) IS NULL OR username = CAST(:username AS VARCHAR))
                          AND (CAST(:documentId AS UUID) IS NULL OR CAST(:documentId AS UUID) = ANY (cited_document_ids))
                        ORDER BY asked_at DESC, id DESC
                        LIMIT :size OFFSET :offset
                        """)
                .param("username", username)
                .param("documentId", documentId)
                .param("size", size)
                .param("offset", (long) page * size)
                .query(this::mapRow)
                .list();
    }

    private QuestionAuditEntry mapRow(ResultSet row, int rowNumber) throws SQLException {
        List<String> cited = new ArrayList<>();
        Array citedArray = row.getArray("cited_document_ids");
        if (citedArray != null) {
            for (Object id : (Object[]) citedArray.getArray()) {
                cited.add(id.toString());
            }
        }
        return new QuestionAuditEntry(
                row.getLong("id"),
                row.getString("username"),
                row.getString("channel"),
                row.getString("question_sha256"),
                row.getInt("question_length"),
                row.getString("audiences"),
                cited,
                row.getBoolean("grounded"),
                row.getTimestamp("asked_at").toInstant());
    }
}

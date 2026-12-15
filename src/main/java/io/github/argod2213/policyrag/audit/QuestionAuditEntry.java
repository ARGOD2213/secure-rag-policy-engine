package io.github.argod2213.policyrag.audit;

import java.time.Instant;
import java.util.List;

/** One row of the {@code question_audit} table, as returned by {@code GET /api/admin/audit}. */
public record QuestionAuditEntry(long id,
                                 String username,
                                 String channel,
                                 String questionSha256,
                                 int questionLength,
                                 String audiences,
                                 List<String> citedDocumentIds,
                                 boolean grounded,
                                 Instant askedAt) {
}

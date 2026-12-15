package io.github.argod2213.policyrag.audit;

import io.github.argod2213.policyrag.access.Audience;
import io.github.argod2213.policyrag.rag.AnswerResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;

/**
 * Document access audit: records who asked a question, when, through which channel, and which
 * documents the answer cited. Called by AskController (REST) and PolicyDocsMcpTools (MCP) after
 * every answered question, cached answers included.
 *
 * <p><b>Why a hash and not the question text:</b> people type personal details into questions
 * ("my sick leave after surgery..."). The audit table is kept long and read by admins, so storing
 * the text would make it a second store of personal data. The SHA-256 of the normalized question
 * still lets an admin prove that a given question was asked (hash it and search) and count repeats.
 * The answer text is not stored either, for the same reason; the cited document ids say what the
 * user was shown.
 */
@Service
public class QuestionAuditService {

    public static final String CHANNEL_API = "API";
    public static final String CHANNEL_MCP = "MCP";

    private static final Logger log = LoggerFactory.getLogger(QuestionAuditService.class);

    private final QuestionAuditRepository repository;

    public QuestionAuditService(QuestionAuditRepository repository) {
        this.repository = repository;
    }

    public void record(String username, String channel, String question, Set<Audience> audiences,
                       AnswerResponse response) {
        // Each document once, in citation order (two chunks of one document count once).
        Set<String> citedDocumentIds = new LinkedHashSet<>();
        for (AnswerResponse.Citation citation : response.citations()) {
            citedDocumentIds.add(citation.documentId());
        }
        // Sorted so the same set of audiences always reads the same.
        Set<String> audienceNames = new TreeSet<>();
        for (Audience audience : audiences) {
            audienceNames.add(audience.name());
        }
        try {
            repository.insert(username, channel, questionHash(question), question.length(),
                    String.join(",", audienceNames), new ArrayList<>(citedDocumentIds), response.grounded(),
                    Instant.now());
        } catch (DataAccessException e) {
            // The user already has a correct, access-checked answer; a failed audit insert is
            // logged loudly but does not turn that into an error. (A stricter compliance rule
            // would fail the request instead.)
            log.error("Could not write question audit row for user={}", username, e);
        }
    }

    public List<QuestionAuditEntry> page(String username, UUID documentId, int page, int size) {
        return repository.findPage(username, documentId, page, size);
    }

    /** SHA-256 of the trimmed, lower-cased question, so "Remote days?" and "remote days? " match. */
    public static String questionHash(String question) {
        String normalized = question.strip().toLowerCase(Locale.ROOT);
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(normalized.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}

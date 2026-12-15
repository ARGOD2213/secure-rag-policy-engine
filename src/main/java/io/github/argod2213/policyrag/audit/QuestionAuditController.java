package io.github.argod2213.policyrag.audit;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

/** Admin-only read access to the question audit trail. */
@RestController
@RequestMapping("/api/admin/audit")
public class QuestionAuditController {

    private final QuestionAuditService audit;

    public QuestionAuditController(QuestionAuditService audit) {
        this.audit = audit;
    }

    /**
     * Spring MVC checks {@code @Min}/{@code @Max} itself (built-in method validation), so a page
     * size above 200 is a 400 problem detail before the database is touched.
     *
     * <p>Newest first, one page at a time. Optional filters: {@code username} (what did this user ask)
     * and {@code documentId} (who was shown this document).
     */
    @GetMapping
    @PreAuthorize("hasRole('ADMIN')")
    public AuditPage list(@RequestParam(required = false) String username,
                          @RequestParam(required = false) UUID documentId,
                          @RequestParam(defaultValue = "0") @Min(0) int page,
                          @RequestParam(defaultValue = "50") @Min(1) @Max(200) int size) {
        List<QuestionAuditEntry> entries = audit.page(username, documentId, page, size);
        return new AuditPage(page, size, entries);
    }

    public record AuditPage(int page, int size, List<QuestionAuditEntry> entries) {
    }
}

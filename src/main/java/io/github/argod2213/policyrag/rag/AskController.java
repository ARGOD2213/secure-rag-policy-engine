package io.github.argod2213.policyrag.rag;

import io.github.argod2213.policyrag.access.Audience;
import io.github.argod2213.policyrag.audit.QuestionAuditService;
import io.github.argod2213.policyrag.security.CurrentUser;
import io.github.argod2213.policyrag.web.RateLimiter;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Set;

@RestController
@RequestMapping("/api")
public class AskController {

    private final AnswerService answers;
    private final CurrentUser currentUser;
    private final RateLimiter rateLimiter;
    private final QuestionAuditService audit;

    public AskController(AnswerService answers, CurrentUser currentUser, RateLimiter rateLimiter,
                         QuestionAuditService audit) {
        this.answers = answers;
        this.currentUser = currentUser;
        this.rateLimiter = rateLimiter;
        this.audit = audit;
    }

    /**
     * Answers a question from the documents the caller may read.
     * Limits per user: requests per minute (checked here) and model tokens per day (checked in
     * AnswerService, only when the answer is not cached). Both answer 429 when exceeded.
     */
    @PostMapping("/ask")
    public AnswerResponse ask(@Valid @RequestBody AskRequest request, Authentication auth) {
        String userName = auth.getName();
        // Rate limit first: a rejected request costs no retrieval and no model tokens.
        rateLimiter.acquire(userName);
        // Audiences come from the verified token's roles, never from the request body.
        Set<Audience> visible = currentUser.visibleAudiences(auth);
        AnswerResponse response = answers.answer(request.question(), request.topK(), visible, userName);
        // Audit every answered question (cached ones too): who, when, which documents were cited.
        audit.record(userName, QuestionAuditService.CHANNEL_API, request.question(), visible, response);
        return response;
    }

    public record AskRequest(@NotBlank @Size(max = 2000) String question,
                             @Min(1) @Max(20) Integer topK) {
    }
}

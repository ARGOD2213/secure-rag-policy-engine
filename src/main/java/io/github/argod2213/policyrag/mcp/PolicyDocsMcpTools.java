package io.github.argod2213.policyrag.mcp;

import io.github.argod2213.policyrag.access.Audience;
import io.github.argod2213.policyrag.audit.QuestionAuditService;
import io.github.argod2213.policyrag.document.PolicyDocument;
import io.github.argod2213.policyrag.document.PolicyDocumentRepository;
import io.github.argod2213.policyrag.rag.AnswerResponse;
import io.github.argod2213.policyrag.rag.AnswerService;
import io.github.argod2213.policyrag.security.CurrentUser;
import io.github.argod2213.policyrag.web.RateLimiter;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.authentication.AuthenticationCredentialsNotFoundException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * The tools an AI assistant can call over MCP ({@code POST /mcp}). Each tool is a thin wrapper
 * around the same services the REST API uses, so there is no second retrieval path:
 * <ul>
 *   <li>{@code ask_policy}    = {@code POST /api/ask}       (AskController)</li>
 *   <li>{@code list_documents} = {@code GET /api/documents} (DocumentController)</li>
 * </ul>
 * The caller is the user whose JWT came with the MCP request. Spring Security has already checked
 * that token before the request reaches the MCP server (see SecurityConfig).
 */
@Component
public class PolicyDocsMcpTools {

    static final int MAX_QUESTION_LENGTH = 2000;

    /*
     * Why ObjectProvider and not AnswerService directly:
     * Spring AI hands every tool bean (this class) to the chat model's tool resolver, and
     * AnswerService needs that chat model. So AnswerService -> chat model -> tool resolver ->
     * this class -> AnswerService would be a loop, and Spring cannot finish creating either
     * bean ("currently in creation"). With ObjectProvider this class only holds a handle and
     * asks for AnswerService the first time a tool is called, after startup has finished.
     * ProductionWiringIT starts the app with the real OpenAI beans to prove the loop is gone.
     */
    private final ObjectProvider<AnswerService> answers;
    private final PolicyDocumentRepository documents;
    private final CurrentUser currentUser;
    private final RateLimiter rateLimiter;
    private final QuestionAuditService audit;

    public PolicyDocsMcpTools(ObjectProvider<AnswerService> answers, PolicyDocumentRepository documents,
                              CurrentUser currentUser, RateLimiter rateLimiter, QuestionAuditService audit) {
        this.answers = answers;
        this.documents = documents;
        this.currentUser = currentUser;
        this.rateLimiter = rateLimiter;
        this.audit = audit;
    }

    @Tool(name = "ask_policy", description = """
            Answers a question about company policy using only the policy documents the signed-in
            user may read. Returns the answer, whether it is grounded, and verified citations
            (document title, chunk and a short snippet). If grounded is false, the documents the
            user can see do not answer the question.""")
    public AnswerResponse askPolicy(@ToolParam(description = "The question, in plain words") String question) {
        if (question == null || question.isBlank()) {
            throw new IllegalArgumentException("question must not be blank");
        }
        if (question.length() > MAX_QUESTION_LENGTH) {
            throw new IllegalArgumentException("question must be at most " + MAX_QUESTION_LENGTH + " characters");
        }
        Authentication auth = requireCaller();
        String userName = auth.getName();
        // Same order as AskController: rate limit first, so a rejected call costs nothing.
        // It is the same per-user bucket, so MCP and REST together get one limit, not two.
        rateLimiter.acquire(userName);
        // Audiences come from the verified token's roles, never from the tool arguments.
        Set<Audience> visible = currentUser.visibleAudiences(auth);
        // AnswerService applies the daily token budget, the answer cache and citation checks.
        AnswerResponse response = answers.getObject().answer(question, null, visible, userName);
        // Same audit trail as the REST API, marked as coming through MCP.
        audit.record(userName, QuestionAuditService.CHANNEL_MCP, question, visible, response);
        return response;
    }

    @Tool(name = "list_documents", description = """
            Lists the policy documents the signed-in user may read: id, title and audience.""")
    public List<DocumentSummary> listDocuments() {
        Authentication auth = requireCaller();
        // Same SQL audience filter as GET /api/documents.
        List<PolicyDocument> visibleDocuments = documents.findByAudienceIn(currentUser.visibleAudiences(auth));
        List<DocumentSummary> summaries = new ArrayList<>();
        for (PolicyDocument document : visibleDocuments) {
            summaries.add(new DocumentSummary(document.id().toString(), document.title(), document.audience()));
        }
        return summaries;
    }

    /**
     * The JWT filter put the caller here. The MCP server runs the tool on the same request thread
     * (servlet transport), so this works. If it is ever missing, refuse instead of answering as
     * an unknown user (fail closed).
     */
    private Authentication requireCaller() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || !auth.isAuthenticated() || auth instanceof AnonymousAuthenticationToken) {
            throw new AuthenticationCredentialsNotFoundException("MCP tool called without an authenticated user");
        }
        return auth;
    }

    /** What list_documents returns per document: enough to pick one, nothing internal. */
    public record DocumentSummary(String id, String title, Audience audience) {
    }
}

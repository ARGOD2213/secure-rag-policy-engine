package io.github.argod2213.policyrag.mcp;

import io.github.argod2213.policyrag.access.AccessPolicy;
import io.github.argod2213.policyrag.audit.QuestionAuditService;
import io.github.argod2213.policyrag.access.Audience;
import io.github.argod2213.policyrag.document.PolicyDocument;
import io.github.argod2213.policyrag.document.PolicyDocumentRepository;
import io.github.argod2213.policyrag.rag.AnswerService;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import io.github.argod2213.policyrag.security.CurrentUser;
import io.github.argod2213.policyrag.web.RateLimitExceededException;
import io.github.argod2213.policyrag.web.RateLimiter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.AuthenticationCredentialsNotFoundException;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import java.time.Duration;
import java.time.Instant;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doThrow;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** The MCP tools apply the same per-user rules as the REST API: roles, rate limit, token budget. */
class PolicyDocsMcpToolsTest {

    private final AnswerService answers = mock(AnswerService.class);
    private final PolicyDocumentRepository documents = mock(PolicyDocumentRepository.class);
    private final RateLimiter rateLimiter = mock(RateLimiter.class);
    private final QuestionAuditService audit = mock(QuestionAuditService.class);
    private final PolicyDocsMcpTools tools =
            new PolicyDocsMcpTools(providerOf(answers), documents, new CurrentUser(new AccessPolicy()), rateLimiter, audit);

    /** The real class asks for AnswerService through an ObjectProvider (see its comment); give it the mock. */
    private static org.springframework.beans.factory.ObjectProvider<AnswerService> providerOf(AnswerService service) {
        return new StaticListableBeanFactory(java.util.Map.of("answerService", service)).getBeanProvider(AnswerService.class);
    }

    @BeforeEach
    void signInAsEmployee() {
        TestingAuthenticationToken alice = new TestingAuthenticationToken("alice", null, "ROLE_EMPLOYEE");
        SecurityContextHolder.getContext().setAuthentication(alice);
    }

    @AfterEach
    void signOut() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void askPolicyUsesTheTokensRolesAndChargesTheUser() {
        tools.askPolicy("How many remote days?");

        verify(rateLimiter).acquire("alice");
        // The user name is passed, so AnswerService charges alice's daily token budget.
        verify(answers).answer("How many remote days?", null, EnumSet.of(Audience.PUBLIC, Audience.EMPLOYEE), "alice");
        verify(audit).record(eq("alice"), eq(QuestionAuditService.CHANNEL_MCP), eq("How many remote days?"),
                eq(EnumSet.of(Audience.PUBLIC, Audience.EMPLOYEE)), any());
    }

    @Test
    void rateLimitedCallNeverReachesTheRagPipeline() {
        doThrow(new RateLimitExceededException(Duration.ofSeconds(2))).when(rateLimiter).acquire("alice");

        assertThatThrownBy(() -> tools.askPolicy("How many remote days?"))
                .isInstanceOf(RateLimitExceededException.class);
        verifyNoInteractions(answers);
    }

    @Test
    void refusesWhenNoUserIsSignedIn() {
        SecurityContextHolder.clearContext();

        assertThatThrownBy(() -> tools.askPolicy("How many remote days?"))
                .isInstanceOf(AuthenticationCredentialsNotFoundException.class);
        assertThatThrownBy(tools::listDocuments)
                .isInstanceOf(AuthenticationCredentialsNotFoundException.class);
        verifyNoInteractions(answers, documents, rateLimiter);
    }

    @Test
    void rejectsBlankOrTooLongQuestions() {
        assertThatThrownBy(() -> tools.askPolicy(" ")).isInstanceOf(IllegalArgumentException.class);
        String tooLong = "a".repeat(PolicyDocsMcpTools.MAX_QUESTION_LENGTH + 1);
        assertThatThrownBy(() -> tools.askPolicy(tooLong)).isInstanceOf(IllegalArgumentException.class);
        verifyNoInteractions(answers, rateLimiter);
    }

    @Test
    void listDocumentsAsksOnlyForTheCallersAudiences() {
        PolicyDocument remoteWork = new PolicyDocument(UUID.randomUUID(), "Remote Work Policy", Audience.EMPLOYEE,
                "remote.md", "text/markdown", "sha", 1, "admin", Instant.now());
        when(documents.findByAudienceIn(Set.of(Audience.PUBLIC, Audience.EMPLOYEE))).thenReturn(List.of(remoteWork));

        List<PolicyDocsMcpTools.DocumentSummary> listed = tools.listDocuments();

        assertThat(listed).containsExactly(new PolicyDocsMcpTools.DocumentSummary(
                remoteWork.id().toString(), "Remote Work Policy", Audience.EMPLOYEE));
    }
}

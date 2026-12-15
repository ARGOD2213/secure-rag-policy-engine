package io.github.argod2213.policyrag.security;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.argod2213.policyrag.access.AccessPolicy;
import io.github.argod2213.policyrag.audit.QuestionAuditService;
import io.github.argod2213.policyrag.access.Audience;
import io.github.argod2213.policyrag.config.AppProperties;
import io.github.argod2213.policyrag.document.DocumentController;
import io.github.argod2213.policyrag.document.DocumentIngestionService;
import io.github.argod2213.policyrag.document.PolicyDocument;
import io.github.argod2213.policyrag.document.PolicyDocumentRepository;
import io.github.argod2213.policyrag.eval.EvalController;
import io.github.argod2213.policyrag.eval.EvalReport;
import io.github.argod2213.policyrag.eval.EvalService;
import io.github.argod2213.policyrag.rag.AnswerResponse;
import io.github.argod2213.policyrag.rag.AnswerService;
import io.github.argod2213.policyrag.rag.AskController;
import io.github.argod2213.policyrag.rag.LlmAnswer;
import io.github.argod2213.policyrag.web.RateLimiter;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import com.nimbusds.jose.jwk.source.ImmutableSecret;

import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Web-layer slice: the real security filter chain, JWT encoder/decoder, method security and
 * controllers, with the RAG and persistence services mocked. Fast, and focused on authentication
 * (401), authorization (403) and role-to-audience mapping.
 */
@WebMvcTest(controllers = {AuthController.class, AskController.class, DocumentController.class, EvalController.class})
@Import({SecurityConfig.class, TokenService.class, RefreshTokenStore.class, CurrentUser.class, AccessPolicy.class,
        RateLimiter.class, LoginThrottle.class})
@EnableConfigurationProperties(AppProperties.class)
@ActiveProfiles("test")
class ApiSecurityWebMvcTest {


    @Autowired
    MockMvc mvc;
    @Autowired
    ObjectMapper json;
    @Autowired
    JwtEncoder encoder;
    @Autowired
    LoginThrottle loginThrottle;

    @MockitoBean
    AnswerService answerService;
    @MockitoBean
    QuestionAuditService questionAuditService;
    @MockitoBean
    DocumentIngestionService ingestion;
    @MockitoBean
    PolicyDocumentRepository repository;
    @MockitoBean
    EvalService evalService;

    // ---- 401: who are you? ------------------------------------------------------------------

    @Test
    void missingTokenIs401WithBearerChallengeAndProblemBody() throws Exception {
        mvc.perform(get("/api/documents"))
                .andExpect(status().isUnauthorized())
                .andExpect(header().string(HttpHeaders.WWW_AUTHENTICATE, containsString("Bearer")))
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.status").value(401))
                .andExpect(jsonPath("$.instance").value("/api/documents"));
    }

    @Test
    void malformedTokenIs401() throws Exception {
        mvc.perform(get("/api/documents").header(HttpHeaders.AUTHORIZATION, "Bearer not-a-jwt"))
                .andExpect(status().isUnauthorized())
                .andExpect(header().string(HttpHeaders.WWW_AUTHENTICATE, containsString("invalid_token")));
    }

    @Test
    void expiredTokenIs401() throws Exception {
        Instant past = Instant.now().minus(2, ChronoUnit.HOURS);
        String token = sign(encoder, claims("alice", "access", List.of("EMPLOYEE"), past, past.plusSeconds(900),
                "secure-rag-policy-engine"));
        mvc.perform(get("/api/documents").header(HttpHeaders.AUTHORIZATION, "Bearer " + token))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void tokenSignedWithAnotherKeyIs401() throws Exception {
        JwtEncoder attacker = new NimbusJwtEncoder(new ImmutableSecret<>(new SecretKeySpec(
                "attacker-secret-attacker-secret-attacker!!".getBytes(StandardCharsets.UTF_8), "HmacSHA256")));
        Instant now = Instant.now();
        String forged = sign(attacker, claims("mallory", "access", List.of("ADMIN"), now, now.plusSeconds(900),
                "secure-rag-policy-engine"));
        mvc.perform(post("/api/eval/run").header(HttpHeaders.AUTHORIZATION, "Bearer " + forged))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void tokenFromAnotherIssuerIs401() throws Exception {
        Instant now = Instant.now();
        String token = sign(encoder, claims("alice", "access", List.of("EMPLOYEE"), now, now.plusSeconds(900),
                "someone-else"));
        mvc.perform(get("/api/documents").header(HttpHeaders.AUTHORIZATION, "Bearer " + token))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void refreshTokenCannotBeUsedAsAccessToken() throws Exception {
        JsonNode tokens = login("admin");
        mvc.perform(get("/api/documents").header(HttpHeaders.AUTHORIZATION, "Bearer " + tokens.get("refreshToken").asText()))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void wrongPasswordAndUnknownUserGetTheSame401() throws Exception {
        String wrongPassword = mvc.perform(post("/api/auth/token").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"alice\",\"password\":\"nope\"}"))
                .andExpect(status().isUnauthorized()).andReturn().getResponse().getContentAsString();
        String unknownUser = mvc.perform(post("/api/auth/token").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"nobody\",\"password\":\"nope\"}"))
                .andExpect(status().isUnauthorized()).andReturn().getResponse().getContentAsString();
        assertThat(json.readTree(wrongPassword).get("detail")).isEqualTo(json.readTree(unknownUser).get("detail"));
    }

    @Test
    void usernameIsLockedAfterFiveFailedLoginsEvenForTheRightPassword() throws Exception {
        // The Spring context (and so the throttle) is shared by the tests in this class: unlock felix at the end.
        try {
            lockOutFelixAndCheck();
        } finally {
            loginThrottle.recordSuccess("felix");
        }
    }

    private void lockOutFelixAndCheck() throws Exception {
        for (int attempt = 0; attempt < 5; attempt++) {
            mvc.perform(post("/api/auth/token").contentType(MediaType.APPLICATION_JSON)
                            .content("{\"username\":\"felix\",\"password\":\"guess" + attempt + "\"}"))
                    .andExpect(status().isUnauthorized());
        }
        mvc.perform(post("/api/auth/token").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"felix\",\"password\":\"password\"}"))
                .andExpect(status().isTooManyRequests())
                .andExpect(header().exists(HttpHeaders.RETRY_AFTER))
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON));
        // Other users are not affected.
        mvc.perform(post("/api/auth/token").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"alice\",\"password\":\"password\"}"))
                .andExpect(status().isOk());
    }

    @Test
    void blankLoginFieldsAre400() throws Exception {
        mvc.perform(post("/api/auth/token").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"alice\",\"password\":\"\"}"))
                .andExpect(status().isBadRequest());
    }

    // ---- 403: we know you, but no -----------------------------------------------------------

    @Test
    void employeeCannotIngestDeleteOrRunEval() throws Exception {
        String alice = bearer("alice");
        mvc.perform(post("/api/documents/text").header(HttpHeaders.AUTHORIZATION, alice)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"title\":\"t\",\"audience\":\"PUBLIC\",\"content\":\"c\"}"))
                .andExpect(status().isForbidden())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.status").value(403));
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                        .delete("/api/documents/" + UUID.randomUUID()).header(HttpHeaders.AUTHORIZATION, alice))
                .andExpect(status().isForbidden());
        mvc.perform(post("/api/eval/run").header(HttpHeaders.AUTHORIZATION, alice))
                .andExpect(status().isForbidden());
        verify(ingestion, never()).ingest(any());
        verify(evalService, never()).run();
    }

    @Test
    void hrRoleDoesNotGrantAdminEndpoints() throws Exception {
        mvc.perform(post("/api/eval/run").header(HttpHeaders.AUTHORIZATION, bearer("hana")))
                .andExpect(status().isForbidden());
    }

    @Test
    void adminCanIngestAndRunEval() throws Exception {
        when(ingestion.ingest(any())).thenReturn(new PolicyDocument(UUID.randomUUID(), "t", Audience.PUBLIC, "t.md",
                "text/markdown", "0".repeat(64), 1, "admin", Instant.now()));
        when(evalService.run()).thenReturn(new EvalReport(0, 1, 1, 1, 1, 0, 0, true, List.of()));
        String admin = bearer("admin");

        mvc.perform(post("/api/documents/text").header(HttpHeaders.AUTHORIZATION, admin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"title\":\"t\",\"audience\":\"PUBLIC\",\"content\":\"c\"}"))
                .andExpect(status().isCreated());
        mvc.perform(post("/api/eval/run").header(HttpHeaders.AUTHORIZATION, admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.accessViolations").value(0));
    }

    // ---- roles -> audiences -----------------------------------------------------------------

    @Test
    void documentListingIsScopedToTheCallersAudiences() throws Exception {
        when(repository.findByAudienceIn(any())).thenReturn(List.of());

        mvc.perform(get("/api/documents").header(HttpHeaders.AUTHORIZATION, bearer("alice"))).andExpect(status().isOk());
        verify(repository).findByAudienceIn(EnumSet.of(Audience.PUBLIC, Audience.EMPLOYEE));

        mvc.perform(get("/api/documents").header(HttpHeaders.AUTHORIZATION, bearer("hana"))).andExpect(status().isOk());
        verify(repository).findByAudienceIn(EnumSet.of(Audience.PUBLIC, Audience.EMPLOYEE, Audience.HR));

        mvc.perform(get("/api/documents").header(HttpHeaders.AUTHORIZATION, bearer("admin"))).andExpect(status().isOk());
        verify(repository).findByAudienceIn(EnumSet.allOf(Audience.class));
    }

    @Test
    void askUsesAudiencesFromTheTokenNotFromTheRequest() throws Exception {
        when(answerService.answer(anyString(), any(), any(), anyString())).thenReturn(new AnswerResponse("q", "a", false,
                LlmAnswer.Confidence.LOW, List.of(), 0, List.of()));

        // An "audience" field in the body is ignored: only the token's roles count.
        mvc.perform(post("/api/ask").header(HttpHeaders.AUTHORIZATION, bearer("felix"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"question\":\"What is the close calendar?\",\"audience\":\"LEGAL\"}"))
                .andExpect(status().isOk());

        verify(answerService).answer(eq("What is the close calendar?"), isNull(),
                eq(Set.copyOf(EnumSet.of(Audience.PUBLIC, Audience.EMPLOYEE, Audience.FINANCE))), eq("felix"));
    }

    @Test
    void askValidatesInput() throws Exception {
        String alice = bearer("alice");
        mvc.perform(post("/api/ask").header(HttpHeaders.AUTHORIZATION, alice).contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("question", "x".repeat(2001)))))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON));
        mvc.perform(post("/api/ask").header(HttpHeaders.AUTHORIZATION, alice).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"question\":\"ok?\",\"topK\":50}"))
                .andExpect(status().isBadRequest());
    }

    // ---- refresh tokens ---------------------------------------------------------------------

    @Test
    void refreshRotatesTokensAndRejectsReplay() throws Exception {
        JsonNode first = login("alice");
        assertThat(first.get("expiresIn").asLong()).isEqualTo(900);
        String refresh = first.get("refreshToken").asText();

        JsonNode second = refresh(refresh).andExpect(status().isOk()).andReturn().getResponse()
                .getContentAsString().transform(this::readTree);
        assertThat(second.get("refreshToken").asText()).isNotEqualTo(refresh);
        mvc.perform(get("/api/documents").header(HttpHeaders.AUTHORIZATION, "Bearer " + second.get("accessToken").asText()))
                .andExpect(status().isOk());

        // Replaying the old refresh token is rejected.
        refresh(refresh).andExpect(status().isUnauthorized());
    }

    @Test
    void logoutRevokesTheRefreshToken() throws Exception {
        String refresh = login("hana").get("refreshToken").asText();
        mvc.perform(post("/api/auth/logout").contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("refreshToken", refresh))))
                .andExpect(status().isNoContent());
        refresh(refresh).andExpect(status().isUnauthorized());
    }

    @Test
    void accessTokenIsNotAcceptedAsRefreshToken() throws Exception {
        refresh(login("alice").get("accessToken").asText()).andExpect(status().isUnauthorized());
        refresh("garbage").andExpect(status().isUnauthorized());
    }

    // ---- helpers ----------------------------------------------------------------------------

    private ResultActions refresh(String token) throws Exception {
        return mvc.perform(post("/api/auth/refresh").contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("refreshToken", token))));
    }

    private JsonNode login(String user) throws Exception {
        String body = mvc.perform(post("/api/auth/token").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"" + user + "\",\"password\":\"password\"}"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        return readTree(body);
    }

    private String bearer(String user) throws Exception {
        return "Bearer " + login(user).get("accessToken").asText();
    }

    private JsonNode readTree(String body) {
        try {
            return json.readTree(body);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static JwtClaimsSet claims(String subject, String use, List<String> roles, Instant issuedAt,
                                       Instant expiresAt, String issuer) {
        return JwtClaimsSet.builder().issuer(issuer).subject(subject).issuedAt(issuedAt).expiresAt(expiresAt)
                .claim("token_use", use).claim("roles", roles).build();
    }

    private static String sign(JwtEncoder encoder, JwtClaimsSet claims) {
        return encoder.encode(JwtEncoderParameters.from(JwsHeader.with(MacAlgorithm.HS256).build(), claims))
                .getTokenValue();
    }

}

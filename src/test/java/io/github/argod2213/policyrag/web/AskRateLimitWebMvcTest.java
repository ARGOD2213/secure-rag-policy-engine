package io.github.argod2213.policyrag.web;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.argod2213.policyrag.access.AccessPolicy;
import io.github.argod2213.policyrag.audit.QuestionAuditService;
import io.github.argod2213.policyrag.config.AppProperties;
import io.github.argod2213.policyrag.rag.AnswerResponse;
import io.github.argod2213.policyrag.rag.AnswerService;
import io.github.argod2213.policyrag.rag.AskController;
import io.github.argod2213.policyrag.rag.LlmAnswer;
import io.github.argod2213.policyrag.rag.ModelUnavailableException;
import io.github.argod2213.policyrag.security.AuthController;
import io.github.argod2213.policyrag.security.CurrentUser;
import io.github.argod2213.policyrag.security.LoginThrottle;
import io.github.argod2213.policyrag.security.RefreshTokenStore;
import io.github.argod2213.policyrag.security.SecurityConfig;
import io.github.argod2213.policyrag.security.TokenService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.net.SocketTimeoutException;
import java.time.Duration;
import java.util.List;

import static org.hamcrest.Matchers.matchesPattern;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(controllers = {AuthController.class, AskController.class})
@Import({SecurityConfig.class, TokenService.class, RefreshTokenStore.class, CurrentUser.class, AccessPolicy.class,
        RateLimiter.class, LoginThrottle.class})
@EnableConfigurationProperties(AppProperties.class)
@ActiveProfiles("test")
@TestPropertySource(properties = "app.rate-limit.ask-requests-per-minute=2")
class AskRateLimitWebMvcTest {

    @Autowired
    MockMvc mvc;
    @Autowired
    ObjectMapper json;

    @MockitoBean
    AnswerService answerService;
    @MockitoBean
    QuestionAuditService questionAuditService;

    @Test
    void thirdQuestionWithinAMinuteGets429WithRetryAfterAndNoModelCall() throws Exception {
        when(answerService.answer(anyString(), any(), any(), anyString())).thenReturn(new AnswerResponse("q", "a", false,
                LlmAnswer.Confidence.LOW, List.of(), 0, List.of()));
        String alice = bearer("alice");

        for (int i = 0; i < 2; i++) {
            ask(alice).andExpect(status().isOk());
        }
        ask(alice)
                .andExpect(status().isTooManyRequests())
                .andExpect(header().string(HttpHeaders.RETRY_AFTER, matchesPattern("[1-9][0-9]?")))
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.status").value(429));

        // Another user is not affected.
        ask(bearer("hana")).andExpect(status().isOk());
        verify(answerService, times(3)).answer(anyString(), any(), any(), anyString());
    }

    @Test
    void modelTimeoutGets503WithRetryAfter() throws Exception {
        when(answerService.answer(anyString(), any(), any(), anyString()))
                .thenThrow(new ModelUnavailableException(new SocketTimeoutException("Read timed out")));

        ask(bearer("admin"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(header().string(HttpHeaders.RETRY_AFTER, "10"))
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.status").value(503));
    }

    @Test
    void exhaustedDailyTokenBudgetGets429WithRetryAfterUntilMidnight() throws Exception {
        when(answerService.answer(anyString(), any(), any(), anyString()))
                .thenThrow(new TokenBudgetExceededException(1000, Duration.ofHours(5)));

        // felix: a user the request-rate test above does not use, so only the token budget applies.
        ask(bearer("felix"))
                .andExpect(status().isTooManyRequests())
                .andExpect(header().string(HttpHeaders.RETRY_AFTER, "18000"))
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.detail").value(org.hamcrest.Matchers.containsString("token budget")));
    }

    private org.springframework.test.web.servlet.ResultActions ask(String bearer) throws Exception {
        return mvc.perform(post("/api/ask").header(HttpHeaders.AUTHORIZATION, bearer)
                .contentType(MediaType.APPLICATION_JSON).content("{\"question\":\"What is PTO?\"}"));
    }

    private String bearer(String user) throws Exception {
        String body = mvc.perform(post("/api/auth/token").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"" + user + "\",\"password\":\"password\"}"))
                .andReturn().getResponse().getContentAsString();
        return "Bearer " + json.readTree(body).get("accessToken").asText();
    }
}

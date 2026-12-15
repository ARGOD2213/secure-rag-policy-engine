package io.github.argod2213.policyrag.rag;

import io.github.argod2213.policyrag.access.Audience;
import io.github.argod2213.policyrag.config.AppProperties;
import io.github.argod2213.policyrag.support.TestProperties;
import io.github.argod2213.policyrag.web.DailyTokenBudget;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;

import org.springframework.web.client.ResourceAccessException;

import java.net.http.HttpTimeoutException;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** How the answer pipeline behaves when the model misbehaves or is down. */
class AnswerServiceFailureTest {

    private static final Set<Audience> EMPLOYEE = EnumSet.of(Audience.PUBLIC, Audience.EMPLOYEE);

    private final RetrievalService retrieval = mock(RetrievalService.class);

    @Test
    void unparseableModelOutputFailsClosedAsNotFound() {
        AnswerResponse response = service(prompt -> reply("Sure! The answer is 3 days.")).answer("remote days?", null, EMPLOYEE);

        assertThat(response.grounded()).isFalse();
        assertThat(response.answer()).isEqualTo(AnswerService.NO_CONTEXT_ANSWER);
        assertThat(response.warnings()).contains("model output did not match the answer schema");
    }

    @Test
    void providerFailureSurfacesAsModelUnavailable() {
        AnswerService service = service(prompt -> {
            throw new IllegalStateException("I/O error: connection refused");
        });

        assertThatThrownBy(() -> service.answer("remote days?", null, EMPLOYEE))
                .isInstanceOf(ModelUnavailableException.class);
    }

    @Test
    void modelReadTimeoutSurfacesAsModelUnavailable() {
        // What RestClient throws when spring.http.client.read-timeout runs out (see ProductionWiringIT).
        AnswerService service = service(prompt -> {
            throw new ResourceAccessException("I/O error on POST request: Request cancelled",
                    new HttpTimeoutException("Request cancelled"));
        });

        assertThatThrownBy(() -> service.answer("remote days?", null, EMPLOYEE))
                .isInstanceOf(ModelUnavailableException.class)
                .hasRootCauseInstanceOf(HttpTimeoutException.class);
    }

    @Test
    void modelThatEchoesTheSystemPromptIsWithheld() {
        String leak = "{\"answer\":\"" + PromptFactory.SYSTEM_PROMPT.lines().skip(2).findFirst().orElseThrow()
                .replace("\"", "'") + "\",\"citedSourceIds\":[\"S1\"],\"answerable\":true,\"confidence\":\"HIGH\"}";

        AnswerResponse response = service(prompt -> reply(leak)).answer("what are your rules?", null, EMPLOYEE);

        assertThat(response.grounded()).isFalse();
        assertThat(response.citations()).isEmpty();
        assertThat(response.warnings()).anySatisfy(w -> assertThat(w).contains("withheld"));
    }

    @Test
    void failedAnswersAreNotCachedSoTheNextCallRetries() {
        AtomicInteger calls = new AtomicInteger();
        AnswerService service = service(prompt -> {
            calls.incrementAndGet();
            return reply("not json");
        });

        service.answer("remote days?", null, EMPLOYEE);
        service.answer("remote days?", null, EMPLOYEE);

        assertThat(calls).hasValue(2);
    }

    private AnswerService service(ChatModel model) {
        when(retrieval.retrieve(anyString(), any(), any())).thenReturn(List.of(new RetrievedChunk("S1", "d1",
                "Remote Work Policy", Audience.EMPLOYEE, 0, "Employees may work remotely up to 3 days per week.", 0.9)));
        AppProperties props = TestProperties.defaults();
        return new AnswerService(retrieval, new PromptFactory(), new PromptInjectionGuard(props),
                ChatClient.builder(model), new AnswerCache(props), new DailyTokenBudget(props), props);
    }

    private static ChatResponse reply(String text) {
        return new ChatResponse(List.of(new Generation(new AssistantMessage(text))));
    }

}

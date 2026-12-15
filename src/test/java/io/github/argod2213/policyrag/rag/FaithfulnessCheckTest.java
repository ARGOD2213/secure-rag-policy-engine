package io.github.argod2213.policyrag.rag;

import io.github.argod2213.policyrag.access.Audience;
import io.github.argod2213.policyrag.config.AppProperties;
import io.github.argod2213.policyrag.support.ExtractiveChatModel;
import io.github.argod2213.policyrag.support.TestProperties;
import io.github.argod2213.policyrag.web.DailyTokenBudget;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;

import java.util.EnumSet;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** FaithfulnessCheck on its own, and inside AnswerService with the stand-in chat models. */
class FaithfulnessCheckTest {

    private static final Set<Audience> EMPLOYEE = EnumSet.of(Audience.PUBLIC, Audience.EMPLOYEE);
    private static final RetrievedChunk REMOTE = new RetrievedChunk("S1", "d1", "Remote Work Policy",
            Audience.EMPLOYEE, 0, "Employees may work remotely up to 3 days per week. "
            + "Each employee receives a one-time home office stipend of $500.", 0.9);

    @Test
    void sentenceCopiedFromTheCitedChunkIsSupported() {
        FaithfulnessCheck.Result result = FaithfulnessCheck.check(
                "Employees may work remotely up to 3 days per week [S1].", List.of(REMOTE), 0.5);

        assertThat(result.score()).isEqualTo(1.0);
        assertThat(result.unsupportedSentences()).isZero();
    }

    @Test
    void sentenceWithFactsNoCitedChunkContainsIsFlagged() {
        FaithfulnessCheck.Result result = FaithfulnessCheck.check(
                "Employees may work remotely up to 3 days per week [S1]. "
                        + "Managers also approve a yearly car allowance of $9,000 [S1].", List.of(REMOTE), 0.5);

        assertThat(result.unsupportedSentences()).isEqualTo(1);
        assertThat(result.score()).isEqualTo(0.5);
    }

    @Test
    void sentencesWithoutKeyTermsAreNotCountedAndNoSourcesMeansUnsupported() {
        assertThat(FaithfulnessCheck.check("Yes. It is.", List.of(REMOTE), 0.5))
                .isEqualTo(new FaithfulnessCheck.Result(1.0, 0));
        assertThat(FaithfulnessCheck.check("Employees work remotely.", List.of(), 0.5))
                .isEqualTo(new FaithfulnessCheck.Result(0.0, 1));
    }

    @Test
    void extractiveStandInModelAnswerIsFullyFaithful() {
        AnswerResponse response = service(new ExtractiveChatModel())
                .answer("How many days per week may employees work remotely?", null, EMPLOYEE);

        assertThat(response.grounded()).isTrue();
        assertThat(response.faithfulness()).isEqualTo(1.0);
        assertThat(response.unsupportedSentences()).isZero();
    }

    @Test
    void inventedSentenceFromTheModelIsCountedButTheAnswerIsStillReturned() {
        String json = "{\"answer\":\"Employees may work remotely up to 3 days per week [S1]. "
                + "Managers also approve a yearly car allowance [S1].\",\"citedSourceIds\":[\"S1\"],"
                + "\"answerable\":true,\"confidence\":\"HIGH\"}";

        AnswerResponse response = service(prompt -> reply(json)).answer("remote days?", null, EMPLOYEE);

        assertThat(response.grounded()).isTrue();
        assertThat(response.unsupportedSentences()).isEqualTo(1);
        assertThat(response.faithfulness()).isEqualTo(0.5);
        assertThat(response.warnings()).isEmpty();   // a report field, not a security warning
    }

    @Test
    void answerThatIsNotGroundedHasNoFaithfulnessScore() {
        String json = "{\"answer\":\"Not covered.\",\"citedSourceIds\":[],\"answerable\":false,\"confidence\":\"LOW\"}";

        AnswerResponse response = service(prompt -> reply(json)).answer("parking rules?", null, EMPLOYEE);

        assertThat(response.grounded()).isFalse();
        assertThat(response.faithfulness()).isNull();
        assertThat(response.unsupportedSentences()).isZero();
    }

    private static AnswerService service(ChatModel model) {
        RetrievalService retrieval = mock(RetrievalService.class);
        when(retrieval.retrieve(anyString(), any(), any())).thenReturn(List.of(REMOTE));
        AppProperties props = TestProperties.defaults();
        return new AnswerService(retrieval, new PromptFactory(), new PromptInjectionGuard(props),
                ChatClient.builder(model), new AnswerCache(props), new DailyTokenBudget(props), props);
    }

    private static ChatResponse reply(String text) {
        return new ChatResponse(List.of(new Generation(new AssistantMessage(text))));
    }
}

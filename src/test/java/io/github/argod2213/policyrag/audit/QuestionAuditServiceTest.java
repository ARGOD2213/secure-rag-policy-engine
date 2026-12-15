package io.github.argod2213.policyrag.audit;

import io.github.argod2213.policyrag.access.Audience;
import io.github.argod2213.policyrag.rag.AnswerResponse;
import io.github.argod2213.policyrag.rag.LlmAnswer;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;

import java.util.EnumSet;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

class QuestionAuditServiceTest {

    private final QuestionAuditRepository repository = mock(QuestionAuditRepository.class);
    private final QuestionAuditService service = new QuestionAuditService(repository);

    @Test
    void storesAHashOfTheQuestionNotTheTextAndEachCitedDocumentOnce() {
        String question = "How many remote days do I get after my surgery?";
        AnswerResponse response = answerCiting("doc-1", "doc-2", "doc-1");

        service.record("alice", QuestionAuditService.CHANNEL_API, question,
                EnumSet.of(Audience.EMPLOYEE, Audience.PUBLIC), response);

        verify(repository).insert(eq("alice"), eq("API"), eq(QuestionAuditService.questionHash(question)),
                eq(question.length()), eq("EMPLOYEE,PUBLIC"), eq(List.of("doc-1", "doc-2")), eq(true), any());
    }

    @Test
    void hashIgnoresCaseAndSurroundingSpaces() {
        assertThat(QuestionAuditService.questionHash("  Remote days? "))
                .isEqualTo(QuestionAuditService.questionHash("remote days?"))
                .hasSize(64)
                .doesNotContain("remote");
    }

    @Test
    void aFailedAuditInsertDoesNotFailTheAnswer() {
        doThrow(new DataAccessResourceFailureException("db down")).when(repository)
                .insert(anyString(), anyString(), anyString(), anyInt(), anyString(), anyList(), anyBoolean(), any());

        assertThatCode(() -> service.record("alice", QuestionAuditService.CHANNEL_MCP, "q",
                EnumSet.of(Audience.PUBLIC), answerCiting())).doesNotThrowAnyException();
    }

    private static AnswerResponse answerCiting(String... documentIds) {
        List<AnswerResponse.Citation> citations = new java.util.ArrayList<>();
        for (int index = 0; index < documentIds.length; index++) {
            citations.add(new AnswerResponse.Citation("S" + (index + 1), documentIds[index], "Title", index, 0.9, "snippet"));
        }
        return new AnswerResponse("q", "a", documentIds.length > 0, LlmAnswer.Confidence.HIGH, citations, 3, List.of());
    }
}

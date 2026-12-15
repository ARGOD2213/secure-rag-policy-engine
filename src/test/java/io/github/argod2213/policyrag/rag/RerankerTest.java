package io.github.argod2213.policyrag.rag;

import org.junit.jupiter.api.Test;
import org.springframework.ai.document.Document;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class RerankerTest {

    @Test
    void candidateCoveringAllQuestionTermsMovesAboveOneCoveringFewer() {
        // Worked example from the Reranker javadoc: n = 4, w = 0.5.
        // 1st: covers 1/3 -> 0.5 * 1.00 + 0.5 * 0.33 = 0.67
        // 3rd: covers 3/3 -> 0.5 * 0.50 + 0.5 * 1.00 = 0.75
        List<Document> candidates = List.of(
                doc("first", "Expense reports are due monthly."),
                doc("second", "Laptops must be encrypted."),
                doc("third", "Hotel expense limit for travel is $250 per night."),
                doc("fourth", "Badges must be worn."));

        List<Document> ranked = Reranker.rerank("travel hotel expense", candidates, 0.5, 4);

        assertThat(ranked).extracting(Document::getId).containsExactly("third", "first", "second", "fourth");
    }

    @Test
    void weightZeroKeepsTheFirstPassOrder() {
        List<Document> candidates = List.of(doc("a", "nothing relevant"), doc("b", "travel hotel expense"));

        assertThat(Reranker.rerank("travel hotel expense", candidates, 0.0, 2))
                .extracting(Document::getId).containsExactly("a", "b");
    }

    @Test
    void keepsAtMostTopK() {
        List<Document> candidates = List.of(doc("a", "x"), doc("b", "y"), doc("c", "z"));

        assertThat(Reranker.rerank("anything", candidates, 0.5, 2)).hasSize(2);
        assertThat(Reranker.rerank("anything", List.of(), 0.5, 2)).isEmpty();
    }

    @Test
    void equalScoresKeepTheFirstPassOrder() {
        // A question with only filler words has no key terms, so only the first-pass position counts.
        List<Document> candidates = List.of(doc("a", "what is it"), doc("b", "what is it"), doc("c", "what is it"));

        assertThat(Reranker.rerank("what is it?", candidates, 1.0, 3))
                .extracting(Document::getId).containsExactly("a", "b", "c");
    }

    @Test
    void keyTermsDropFillerWordsAndPluralsButKeepAmountsAndCodes() {
        assertThat(KeyTerms.of("How many days per week can employees work remotely? $500 L3 3"))
                .containsExactly("day", "week", "employee", "work", "remotely", "$500", "l3", "3");
        assertThat(KeyTerms.of(null)).isEmpty();
        assertThat(KeyTerms.overlap(KeyTerms.of("hotel expense"), KeyTerms.of("expenses for a hotel"))).isEqualTo(1.0);
    }

    private static Document doc(String id, String text) {
        return Document.builder().id(id).text(text).build();
    }
}

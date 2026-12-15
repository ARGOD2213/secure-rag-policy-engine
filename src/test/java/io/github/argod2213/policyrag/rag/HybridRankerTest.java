package io.github.argod2213.policyrag.rag;

import org.junit.jupiter.api.Test;
import org.springframework.ai.document.Document;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class HybridRankerTest {

    @Test
    void chunkFoundByBothSearchesRanksFirst() {
        List<Document> vector = List.of(doc("a", 0.9), doc("b", 0.8), doc("c", 0.7));
        List<Document> keyword = List.of(doc("c", null), doc("d", null));

        List<Document> fused = HybridRanker.fuse(vector, keyword, 60, 3);

        assertThat(fused).extracting(Document::getId).containsExactly("c", "a", "b");
    }

    @Test
    void keepsTheVectorCopySoTheSimilarityScoreSurvives() {
        List<Document> fused = HybridRanker.fuse(List.of(doc("a", 0.9)), List.of(doc("a", null)), 60, 5);
        assertThat(fused).singleElement().satisfies(d -> assertThat(d.getScore()).isEqualTo(0.9));
    }

    @Test
    void keywordOnlyHitsAreAddedWhenThereIsRoom() {
        List<Document> fused = HybridRanker.fuse(List.of(doc("a", 0.5)), List.of(doc("z", null)), 60, 5);
        assertThat(fused).extracting(Document::getId).containsExactly("a", "z");
    }

    @Test
    void emptyInputsGiveEmptyResult() {
        assertThat(HybridRanker.fuse(List.of(), List.of(), 60, 5)).isEmpty();
    }

    private static Document doc(String id, Double score) {
        return Document.builder().id(id).text("t " + id).score(score).build();
    }
}

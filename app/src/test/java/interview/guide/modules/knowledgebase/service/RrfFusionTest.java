package interview.guide.modules.knowledgebase.service;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.document.Document;

import static org.assertj.core.api.Assertions.assertThat;

class RrfFusionTest {

  @Test
  @DisplayName("重复 ID 在每路只计一次，双路命中保留原向量文档和余弦分")
  void fusesByRankAndRetainsVectorDocument() {
    var first = vector("first", 0.97);
    var overlap = vector("overlap", 0.61);
    var lexicalOverlap = lexical("overlap");
    var lexicalOnly = lexical("lexical");
    var fused = RrfFusion.fuse(List.of(first, first, overlap),
        List.of(lexicalOverlap, lexicalOnly), 60, 3);

    assertThat(fused).extracting(Document::getId).containsExactly("overlap", "first", "lexical");
    assertThat(fused.getFirst()).isSameAs(overlap);
    assertThat(fused.getFirst().getScore()).isEqualTo(0.61);
    assertThat(fused.getFirst().getMetadata()).doesNotContainKey("rag_lexical_only");
    assertThat(fused.getLast()).isSameAs(lexicalOnly);
    assertThat(fused.getLast().getScore()).isNull();
    assertThat(RrfFusion.fuse(List.of(overlap),
        List.of(lexicalOnly, lexicalOnly, lexicalOverlap), 60, 2))
        .containsExactly(overlap, lexicalOnly);
  }

  @Test
  @DisplayName("互换两路排名产生同分时，按首次出现顺序排序并截断")
  void breaksTiesByFirstAppearance() {
    var first = vector("z", 0.72);
    var second = vector("a", 0.93);
    var vector = List.of(first, second);
    var lexical = List.of(lexical("a"), lexical("z"));

    assertThat(RrfFusion.fuse(vector, lexical, 60, 2)).containsExactly(first, second);
    assertThat(RrfFusion.fuse(vector, lexical, 60, 1)).containsExactly(first);
  }

  @Test
  @DisplayName("任一路为空时保持另一条路径的排名并截取唯一文档")
  void fallsBackToEitherArm() {
    var vectorFirst = vector("v1", 0.63);
    var vectorSecond = vector("v2", 0.98);
    var lexicalFirst = lexical("l1");
    var lexicalSecond = lexical("l2");

    assertThat(RrfFusion.fuse(List.of(vectorFirst, vectorFirst, vectorSecond), List.of(), 60, 2))
        .containsExactly(vectorFirst, vectorSecond);
    assertThat(RrfFusion.fuse(List.of(), List.of(lexicalFirst, lexicalFirst, lexicalSecond,
        lexical("l3")), 60, 2)).containsExactly(lexicalFirst, lexicalSecond);
    assertThat(RrfFusion.fuse(List.of(), List.of(), 60, 2)).isEmpty();
  }

  @Test
  @DisplayName("纯词法结果保留原元数据并标记词法来源，余弦分为空")
  void marksLexicalOnlyResultsWithoutChangingMetadata() {
    var input = Document.builder().id("l1").text("词法片段")
        .metadata(Map.of("distance", 0.25, "title", "章节")).score(0.9).build();
    var result = RrfFusion.fuse(List.of(), List.of(input), 60, 1).getFirst();

    assertThat(result.getId()).isEqualTo(input.getId());
    assertThat(result.getText()).isEqualTo(input.getText());
    assertThat(result.getScore()).isNull();
    assertThat(result.getMetadata()).containsAllEntriesOf(input.getMetadata())
        .containsEntry("rag_lexical_only", true);
  }

  private static Document vector(String id, double score) {
    return Document.builder().id(id).text("向量片段").score(score).build();
  }

  private static Document lexical(String id) {
    return Document.builder().id(id).text("词法片段")
        .metadata(Map.of("rag_lexical_only", true)).build();
  }
}

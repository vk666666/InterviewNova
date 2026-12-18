package interview.guide.modules.knowledgebase.repository;

import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

class LexicalSearchRepositoryTest {

  @Test
  @DisplayName("无有效 token 或无知识库范围时直接返回空结果")
  void skipsQueriesWithoutTokensOrScope() {
    var jdbc = mock(JdbcTemplate.class);
    var repository = new LexicalSearchRepository(jdbc, new ObjectMapper());

    assertThat(repository.search("Java", List.of(), 20)).isEmpty();
    assertThat(repository.search("😀! & | :* 'Ａ", List.of(1L), 20)).isEmpty();
    assertThat(repository.search(null, List.of(1L), 20)).isEmpty();
    assertThat(repository.search("Java", List.of(1L), 0)).isEmpty();
    verifyNoInteractions(jdbc);
  }
}

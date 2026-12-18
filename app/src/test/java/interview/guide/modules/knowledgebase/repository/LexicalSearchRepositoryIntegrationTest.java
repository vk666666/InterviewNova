package interview.guide.modules.knowledgebase.repository;

import interview.guide.modules.knowledgebase.service.ZhBigramTokenizer;
import java.util.List;
import java.util.Map;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.document.Document;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;

@Testcontainers(disabledWithoutDocker = true)
class LexicalSearchRepositoryIntegrationTest {

  private static final String BACKFILLED_ID = "00000000-0000-0000-0000-000000000001";
  private static final String TIED_ID = "00000000-0000-0000-0000-000000000002";
  private static final String BEST_ID = "00000000-0000-0000-0000-000000000003";
  private static final String OTHER_KB_ID = "00000000-0000-0000-0000-000000000004";
  private static final String BEST_CONTENT = "Java Java 中文 𠀀𠀁";

  @Container
  static final GenericContainer<?> POSTGRES = new GenericContainer<>("pgvector/pgvector:pg16")
      .withEnv("POSTGRES_PASSWORD", "test-only").withExposedPorts(5432)
      .waitingFor(Wait.forLogMessage(".*database system is ready to accept connections.*", 2));

  private static JdbcTemplate jdbc;
  private static LexicalSearchRepository repository;

  @BeforeAll
  static void migrateVectorStore() {
    var source = new DriverManagerDataSource("jdbc:postgresql://" + POSTGRES.getHost() + ":"
        + POSTGRES.getMappedPort(5432) + "/postgres", "postgres", "test-only");
    Flyway.configure().dataSource(source).target("20261218.2").load().migrate();
    jdbc = new JdbcTemplate(source);
    repository = new LexicalSearchRepository(jdbc, new ObjectMapper());
    jdbc.update("""
        INSERT INTO llm_provider_config
          (id, base_url, api_key_ciphertext, api_key_nonce, model, embedding_model,
           embedding_dimensions, supports_embedding, enabled, builtin, created_at, updated_at)
        VALUES ('lexical-test', 'https://example.invalid', 'test', 'test', 'chat',
          'embed', 1024, true, true, false, now(), now())
        """);
    jdbc.update("""
        INSERT INTO llm_global_setting
          (id, created_at, default_chat_provider_id, default_embedding_provider_id, updated_at)
        VALUES (1, now(), 'lexical-test', 'lexical-test', now())
        """);
    insert(BACKFILLED_ID, "Java", """
        {"kb_id":"1","distance":0.25,"attrs":{"name":"旧文档","tags":["java",1]}}
        """);

    Flyway.configure().dataSource(source).target("20261218.3").load().migrate();
    insert(TIED_ID, "Java", """
        {"kb_id":"1"}
        """);
    insert(BEST_ID, BEST_CONTENT, """
        {"kb_id":"1"}
        """);
    insert(OTHER_KB_ID, "中文", """
        {"kb_id":"2"}
        """);
    insert("00000000-0000-0000-0000-000000000005", BEST_CONTENT, """
        {"kb_id":"pending:1:job","kb_target_id":"1","source_kb_id":"1"}
        """);
    insert("00000000-0000-0000-0000-000000000006", BEST_CONTENT, """
        {"kb_id":"10","source_kb_id":"1"}
        """);
    insert("00000000-0000-0000-0000-000000000007", null, """
        {"kb_id":"1"}
        """);
  }

  @Test
  @DisplayName("真实 PostgreSQL 的分词与 Java 一致，覆盖各中日韩汉字区间的边界")
  void postgresMatchesJavaAcrossCodePointBoundaries() {
    assertTokenizerParity(null);
    assertTokenizerParity("");
    assertTokenizerParity(" Ａ😀　| & !' :* ");
    assertTokenizerParity("Iİıi A9z_1 éE e\u0301 你好你好、界。𠀀中𰀀");
    int[][] ranges = {
        {0x3400, 0x4DBF}, {0x4E00, 0x9FFF}, {0xF900, 0xFAFF}, {0x20000, 0x2A6DF},
        {0x2A700, 0x2EBEF}, {0x2EBF0, 0x2EE5F}, {0x2F800, 0x2FA1F}, {0x30000, 0x3347F}
    };
    for (int[] range : ranges) {
      int[] points = {range[0] - 1, range[0], '中', range[1], range[1] + 1};
      assertTokenizerParity(new String(points, 0, points.length));
    }
  }

  @Test
  @DisplayName("存量和新写入行可进行 OR 检索，按相关性和 UUID 排序并隔离 pending")
  void searchesGeneratedIndexAndFiltersByExactKbId() {
    String query = "JAVA' | !中文:* & (++)";
    var hits = repository.search(query, List.of(1L), 20);
    assertThat(hits).extracting(Document::getId).containsExactly(BEST_ID, BACKFILLED_ID, TIED_ID);
    assertThat(hits.getFirst().getText()).isEqualTo(BEST_CONTENT);
    assertThat(repository.search(query, List.of(1L), 2)).extracting(Document::getId)
        .containsExactly(BEST_ID, BACKFILLED_ID);
    assertThat(repository.search(query, List.of(1L, 2L), 20)).extracting(Document::getId)
        .containsExactlyInAnyOrder(BEST_ID, BACKFILLED_ID, TIED_ID, OTHER_KB_ID);
    assertThat(repository.search("𠀀𠀁", List.of(1L), 20)).extracting(Document::getId)
        .containsExactly(BEST_ID);

    Document backfilled = hits.get(1);
    assertThat(backfilled.getScore()).isNull();
    assertThat(backfilled.getMetadata()).containsEntry("kb_id", "1")
        .containsEntry("distance", 0.25)
        .containsEntry("attrs", Map.of("name", "旧文档", "tags", List.of("java", 1)))
        .containsEntry("rag_lexical_only", true);
  }

  private static void assertTokenizerParity(String input) {
    assertThat(jdbc.queryForObject("SELECT zh_bigram_text(?::text)", String.class, input))
        .as("分词输入 %s", input)
        .isEqualTo(String.join(" ", ZhBigramTokenizer.tokenize(input)));
  }

  private static void insert(String id, String content, String metadata) {
    jdbc.update("""
        INSERT INTO vector_store (id, content, metadata)
        SELECT ?::uuid, ?,
          (?::jsonb || jsonb_build_object('embedding_profile', embedding_profile(p)))::json
        FROM llm_provider_config p WHERE p.id = 'lexical-test'
        """, id, content, metadata);
  }
}

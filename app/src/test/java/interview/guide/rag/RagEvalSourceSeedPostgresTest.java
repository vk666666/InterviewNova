package interview.guide.rag;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import interview.guide.modules.llmprovider.service.ApiKeyEncryptionService;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@Testcontainers(disabledWithoutDocker = true)
class RagEvalSourceSeedPostgresTest {
  @Container
  static final GenericContainer<?> POSTGRES = new GenericContainer<>("pgvector/pgvector:pg16")
      .withEnv("POSTGRES_DB", "interview_guide_source")
      .withEnv("POSTGRES_HOST_AUTH_METHOD", "trust")
      .withExposedPorts(5432)
      .waitingFor(Wait.forLogMessage(".*database system is ready to accept connections.*", 2));

  @Test
  @DisplayName("真实 PG 迁移和重试写入保留两个 Provider 的公开配置及可解密凭证")
  void seedsPublicSettingsAndEncryptsCredentials() throws Exception {
    var env = environment();
    var baseline = RagEvalSourceSeedTest.baseline();
    RagEvalSourceSeed.seed(baseline, env);
    RagEvalSourceSeed.seed(baseline, env);

    var target = RagEvalIsolation.target(env);
    try (var context = RagEvalSourceSeed.encryptionContext(env.get("APP_AI_CONFIG_ENCRYPTION_KEY"));
        var conn = DriverManager.getConnection(target.databaseUrl(target.sourceDatabase()), "postgres", "");
        var statement = conn.createStatement()) {
      var encryption = context.getBean(ApiKeyEncryptionService.class);
      try (var rows = statement.executeQuery("""
          SELECT p.*, s.default_chat_provider_id, s.default_embedding_provider_id
          FROM llm_provider_config p CROSS JOIN llm_global_setting s WHERE s.id = 1
          ORDER BY p.id
          """)) {
        assertThat(rows.next()).isTrue();
        assertThat(rows.getString("id")).isEqualTo("chat");
        assertThat(rows.getString("default_chat_provider_id")).isEqualTo("chat");
        assertThat(rows.getString("default_embedding_provider_id")).isEqualTo("embed");
        assertThat(rows.getString("base_url")).isEqualTo("https://chat.example.invalid/v1");
        assertThat(rows.getString("model")).isEqualTo("test-chat");
        assertThat(rows.getDouble("temperature")).isEqualTo(0.27);
        assertThat(rows.getObject("embedding_dimensions")).isNull();
        assertThat(rows.getBoolean("supports_embedding")).isFalse();
        String chatKey = env.get("RAG_EVAL_CHAT_API_KEY");
        String nonce = rows.getString("api_key_nonce");
        String ciphertext = rows.getString("api_key_ciphertext");
        assertThat(ciphertext.contains(chatKey)).isFalse();
        assertThat(encryption.decrypt(nonce, ciphertext).equals(chatKey)).isTrue();

        assertThat(rows.next()).isTrue();
        assertThat(rows.getString("id")).isEqualTo("embed");
        assertThat(rows.getString("base_url")).isEqualTo("https://embed.example.invalid/v1");
        assertThat(rows.getString("embedding_model")).isEqualTo("test-embedding");
        assertThat(rows.getInt("embedding_dimensions")).isEqualTo(1024);
        assertThat(rows.getObject("temperature")).isNull();
        assertThat(rows.getBoolean("supports_embedding")).isTrue();
        String embeddingKey = encryption.decrypt(rows.getString("api_key_nonce"),
            rows.getString("api_key_ciphertext"));
        assertThat(embeddingKey.equals(env.get("RAG_EVAL_EMBEDDING_API_KEY"))).isTrue();
        assertThat(rows.next()).isFalse();
      }
    }
  }

  @Test
  @DisplayName("真实 PG 已持有评测锁时拒绝 seed")
  void refusesToSeedWhileEvaluationHoldsLock() throws Exception {
    var env = environment();
    try (var isolation = RagEvalIsolation.open(RagEvalIsolation.target(env), "postgres", "")) {
      assertThatThrownBy(() -> RagEvalSourceSeed.seed(RagEvalSourceSeedTest.baseline(), env))
          .isInstanceOf(SQLException.class).hasMessageContaining("另一个评测");
    }
  }

  private static Map<String, String> environment() {
    var env = RagEvalIsolationTest.environment();
    env.put("POSTGRES_HOST", POSTGRES.getHost());
    env.put("POSTGRES_PORT", POSTGRES.getMappedPort(5432).toString());
    env.put("POSTGRES_DB", "interview_guide_source");
    env.put("RAG_EVAL_CHAT_API_KEY", UUID.randomUUID().toString());
    env.put("RAG_EVAL_EMBEDDING_API_KEY", UUID.randomUUID().toString());
    env.put("APP_AI_CONFIG_ENCRYPTION_KEY", UUID.randomUUID().toString());
    return env;
  }
}

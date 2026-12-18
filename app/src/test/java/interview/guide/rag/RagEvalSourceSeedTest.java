package interview.guide.rag;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class RagEvalSourceSeedTest {
  private static final String DASHSCOPE = "https://dashscope.aliyuncs.com/compatible-mode/v1";

  @Test
  @DisplayName("无凭证时只报告缺失变量名，无需数据库或模型连接")
  void reportsMissingCredentialsOffline() {
    var env = RagEvalIsolationTest.environment();
    env.put("POSTGRES_PORT", "1");
    env.put("REDIS_PORT", "2");
    String unrelatedKey = UUID.randomUUID().toString();
    env.put("AI_BAILIAN_API_KEY", unrelatedKey);

    var report = RagEvalSourceSeed.inspect(baseline(), env);

    assertThat(report).containsEntry("ready", false).containsEntry("missing", List.of(
        "RAG_EVAL_CHAT_API_KEY", "RAG_EVAL_EMBEDDING_API_KEY", "APP_AI_CONFIG_ENCRYPTION_KEY"));
    assertThat(report.toString()).doesNotContain(unrelatedKey);
  }

  @ParameterizedTest
  @ValueSource(strings = {"https://dashscope.aliyuncs.com.attacker.invalid/v1",
      "https://dashscope.aliyuncs.com:8443/v1", "http://dashscope.aliyuncs.com/v1"})
  @DisplayName("百炼兼容凭证只匹配 DashScope HTTPS 服务")
  void doesNotUseBailianForOtherEndpoint(String address) {
    var env = RagEvalIsolationTest.environment();
    env.put("AI_BAILIAN_API_KEY", UUID.randomUUID().toString());
    env.put("APP_AI_CONFIG_ENCRYPTION_KEY", UUID.randomUUID().toString());

    assertThat(RagEvalSourceSeed.inspect(baseline(address, DASHSCOPE, false), env))
        .containsEntry("ready", false)
        .containsEntry("missing", List.of("RAG_EVAL_CHAT_API_KEY"));
  }

  @Test
  @DisplayName("同一个 Provider 可共用明确提供的凭证")
  void reusesCredentialForSameProvider() {
    var env = RagEvalIsolationTest.environment();
    env.put("RAG_EVAL_EMBEDDING_API_KEY", UUID.randomUUID().toString());
    env.put("APP_AI_CONFIG_ENCRYPTION_KEY", UUID.randomUUID().toString());

    assertThat(RagEvalSourceSeed.inspect(baseline(null, DASHSCOPE, true), env))
        .containsEntry("ready", true).containsEntry("missing", List.of());
  }

  @Test
  @DisplayName("同一 Provider 的两份冲突凭证在检查阶段失败")
  void refusesConflictingCredentialsForSameProvider() {
    var env = RagEvalIsolationTest.environment();
    env.put("RAG_EVAL_CHAT_API_KEY", UUID.randomUUID().toString());
    env.put("RAG_EVAL_EMBEDDING_API_KEY", UUID.randomUUID().toString());

    assertThatThrownBy(() -> RagEvalSourceSeed.inspect(baseline(null, DASHSCOPE, true), env))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("同一个 Provider");
  }

  @Test
  @DisplayName("不同 Provider 各自需要对应的凭证")
  void roleCredentialDoesNotCrossProviders() {
    var env = RagEvalIsolationTest.environment();
    env.put("RAG_EVAL_CHAT_API_KEY", UUID.randomUUID().toString());
    env.put("APP_AI_CONFIG_ENCRYPTION_KEY", UUID.randomUUID().toString());

    assertThat(RagEvalSourceSeed.inspect(baseline(), env))
        .containsEntry("ready", false)
        .containsEntry("missing", List.of("RAG_EVAL_EMBEDDING_API_KEY"));
  }

  @ParameterizedTest
  @CsvSource({"POSTGRES_PORT,5432", "REDIS_PORT,6379", "REDIS_DATABASE,0",
      "POSTGRES_HOST,external.invalid", "POSTGRES_DB,interview_guide_rag_eval"})
  @DisplayName("检查和写入入口都先拒绝非隔离配置")
  void rejectsUnsafeTarget(String setting, String value) {
    var env = RagEvalIsolationTest.environment();
    env.put(setting, value);

    assertThatThrownBy(() -> RagEvalSourceSeed.inspect(Map.of(), env))
        .isInstanceOf(IllegalArgumentException.class).hasMessageNotContaining("基线");
    assertThatThrownBy(() -> RagEvalSourceSeed.seed(Map.of(), env))
        .isInstanceOf(IllegalArgumentException.class).hasMessageNotContaining("基线");
  }

  @Test
  @DisplayName("基线缺少 Provider 快照时不能进入凭证跳过分支")
  void refusesMissingProviderSnapshot() {
    assertThatThrownBy(() -> RagEvalSourceSeed.inspect(Map.of(), RagEvalIsolationTest.environment()))
        .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("environment");
  }

  @Test
  @DisplayName("基线缺少 Embedding 支持标志时禁止猜测 Provider 能力")
  void refusesMissingEmbeddingCapability() {
    var baseline = baseline();
    ((Map<?, ?>) baseline.get("environment")).remove("provider:embed.supportsEmbedding");

    assertThatThrownBy(() -> RagEvalSourceSeed.inspect(baseline, RagEvalIsolationTest.environment()))
        .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("supportsEmbedding");
  }

  static Map<String, Object> baseline() {
    return baseline("https://chat.example.invalid/v1", "https://embed.example.invalid/v1", false);
  }

  @Test
  @DisplayName("脱敏参考报告仅提示重新生成基线，不能连接数据库或发送凭证")
  void redactedReferenceCannotSeedProviders() {
    var reference = new LinkedHashMap<>(baseline());
    reference.put("publication", Map.of("requiresRebaseline", true));
    var env = RagEvalIsolationTest.environment();
    env.put("POSTGRES_PORT", "1");
    assertThat(RagEvalSourceSeed.inspect(reference, env))
        .containsEntry("ready", false).containsEntry("missing", List.of("PUBLIC_BASELINE_REQUIRED"));
    assertThatThrownBy(() -> RagEvalSourceSeed.seed(reference, env))
        .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("脱敏参考报告");
  }

  private static Map<String, Object> baseline(String chatUrl, String embeddingUrl, boolean shared) {
    var environment = new LinkedHashMap<String, Object>();
    environment.put("defaultChatProvider", shared ? "embed" : "chat");
    environment.put("defaultEmbeddingProvider", "embed");
    environment.put("provider:embed.baseUrl", embeddingUrl);
    environment.put("provider:embed.model", "unused-chat-model");
    environment.put("provider:embed.embeddingModel", "test-embedding");
    environment.put("provider:embed.embeddingDimensions", 1024);
    environment.put("provider:embed.temperature", null);
    environment.put("provider:embed.supportsEmbedding", true);
    if (!shared) {
      environment.put("provider:chat.baseUrl", chatUrl);
      environment.put("provider:chat.model", "test-chat");
      environment.put("provider:chat.embeddingModel", null);
      environment.put("provider:chat.embeddingDimensions", null);
      environment.put("provider:chat.temperature", 0.27);
      environment.put("provider:chat.supportsEmbedding", false);
    }
    return Map.of("environment", environment);
  }
}

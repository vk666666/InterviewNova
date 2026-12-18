package interview.guide.rag;

import interview.guide.common.config.LlmProviderProperties;
import interview.guide.modules.llmprovider.service.ApiKeyEncryptionService;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.flywaydb.core.Flyway;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import tools.jackson.core.JacksonException;

/** Prepares the explicitly isolated source from a baseline's public provider settings. */
public final class RagEvalSourceSeed {
  private static final String CHAT_KEY = "RAG_EVAL_CHAT_API_KEY";
  private static final String EMBEDDING_KEY = "RAG_EVAL_EMBEDDING_API_KEY";
  private static final String ENCRYPTION_KEY = "APP_AI_CONFIG_ENCRYPTION_KEY";

  private RagEvalSourceSeed() {}

  public static void main(String[] args) throws IOException {
    if (args.length != 3 || !(args[0].equals("inspect") || args[0].equals("seed"))) {
      throw new IllegalArgumentException("用法: inspect|seed baseline.json outdir");
    }
    Map<String, Object> baseline;
    try {
      baseline = RagEvalComparison.read(args[1]);
    } catch (IOException | JacksonException e) {
      throw new IOException("无法读取评测基线");
    }
    var env = System.getenv();
    if (args[0].equals("inspect")) {
      System.out.println(RagEvalComparison.write(Path.of(args[2]), "source-inspect",
          inspect(baseline, env)));
    } else {
      try {
        seed(baseline, env);
      } catch (SQLException e) {
        throw new IllegalStateException("评测源库写入失败，SQLSTATE=" + e.getSQLState());
      } catch (RuntimeException e) {
        throw new IllegalStateException("评测源库初始化失败，请检查隔离、Provider 快照及凭证");
      }
      System.out.println(RagEvalComparison.write(Path.of(args[2]), "source-seed",
          Map.of("schemaVersion", "rag-source-seed-v1", "ready", true, "missing", List.of())));
    }
  }

  static Map<String, Object> inspect(Map<String, Object> baseline, Map<String, String> env) {
    RagEvalIsolation.target(env);
    if (RagEvalComparison.requiresRebaseline(baseline)) {
      return Map.of("schemaVersion", "rag-source-seed-v1", "ready", false,
          "missing", List.of("PUBLIC_BASELINE_REQUIRED"));
    }
    Providers providers = Providers.from(baseline);
    return readiness(providers, env);
  }

  private static Map<String, Object> readiness(Providers providers, Map<String, String> env) {
    List<String> missing = new ArrayList<>();
    String chatKey = providers.chatKey(env);
    String embeddingKey = providers.embeddingKey(env);
    if (chatKey == null) {
      missing.add(CHAT_KEY);
    }
    if (embeddingKey == null) {
      missing.add(EMBEDDING_KEY);
    }
    if (providers.shared() && chatKey != null && !chatKey.equals(embeddingKey)) {
      throw new IllegalArgumentException("同一个 Provider 只能配置一份 API Key");
    }
    if (value(env, ENCRYPTION_KEY) == null) {
      missing.add(ENCRYPTION_KEY);
    }
    return Map.of("schemaVersion", "rag-source-seed-v1", "ready", missing.isEmpty(),
        "missing", missing);
  }

  static void seed(Map<String, Object> baseline, Map<String, String> env) throws SQLException {
    RagEvalIsolation.Target target = RagEvalIsolation.target(env);
    if (RagEvalComparison.requiresRebaseline(baseline)) {
      throw new IllegalArgumentException("脱敏参考报告不能配置 Provider，须重新生成公开基线");
    }
    Providers providers = Providers.from(baseline);
    if (!Boolean.TRUE.equals(readiness(providers, env).get("ready"))) {
      throw new IllegalArgumentException("评测源库凭证缺失");
    }
    String chatKey = providers.chatKey(env);
    String embeddingKey = providers.embeddingKey(env);

    String user = env.getOrDefault("POSTGRES_USER", "postgres");
    String password = env.getOrDefault("POSTGRES_PASSWORD", "");
    String url = target.databaseUrl(target.sourceDatabase()) + "?connectTimeout=5";
    try (var context = encryptionContext(env.get(ENCRYPTION_KEY))) {
      var encryption = context.getBean(ApiKeyEncryptionService.class);
      var chatCredential = encryption.encrypt(chatKey);
      var embeddingCredential = providers.shared() ? chatCredential : encryption.encrypt(embeddingKey);
      try (var isolation = RagEvalIsolation.open(target, user, password)) {
        Flyway.configure().dataSource(url, user, password).load().migrate();
        try (var connection = DriverManager.getConnection(url, user, password)) {
          connection.setAutoCommit(false);
          try {
            upsertProvider(connection, providers.chat(), chatCredential);
            if (!providers.shared()) {
              upsertProvider(connection, providers.embedding(), embeddingCredential);
            }
            setDefaults(connection, providers);
            connection.commit();
          } catch (SQLException | RuntimeException e) {
            connection.rollback();
            throw e;
          }
        }
      }
    }
  }

  static AnnotationConfigApplicationContext encryptionContext(String key) {
    var context = new AnnotationConfigApplicationContext();
    var properties = new LlmProviderProperties();
    properties.getSecurity().setApiKeyEncryptionKey(key);
    context.registerBean(LlmProviderProperties.class, () -> properties);
    context.registerBean(ApiKeyEncryptionService.class);
    context.refresh();
    return context;
  }

  private static void upsertProvider(Connection connection, Provider provider,
      ApiKeyEncryptionService.EncryptedValue credential) throws SQLException {
    try (var statement = connection.prepareStatement("""
        INSERT INTO llm_provider_config
          (id, base_url, api_key_ciphertext, api_key_nonce, model, embedding_model,
           embedding_dimensions, supports_embedding, temperature, enabled, builtin,
           created_at, updated_at)
        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, true, false, now(), now())
        ON CONFLICT (id) DO UPDATE SET
          base_url = EXCLUDED.base_url, api_key_ciphertext = EXCLUDED.api_key_ciphertext,
          api_key_nonce = EXCLUDED.api_key_nonce, model = EXCLUDED.model,
          embedding_model = EXCLUDED.embedding_model,
          embedding_dimensions = EXCLUDED.embedding_dimensions,
          supports_embedding = EXCLUDED.supports_embedding, temperature = EXCLUDED.temperature,
          enabled = true, updated_at = now()
        """)) {
      statement.setString(1, provider.id());
      statement.setString(2, provider.baseUrl());
      statement.setString(3, credential.ciphertext());
      statement.setString(4, credential.nonce());
      statement.setString(5, provider.model());
      statement.setString(6, provider.embeddingModel());
      statement.setObject(7, provider.dimensions());
      statement.setBoolean(8, provider.supportsEmbedding());
      statement.setObject(9, provider.temperature());
      statement.executeUpdate();
    }
  }

  private static void setDefaults(Connection connection, Providers providers) throws SQLException {
    try (var statement = connection.prepareStatement("""
        INSERT INTO llm_global_setting
          (id, default_chat_provider_id, default_embedding_provider_id, created_at, updated_at)
        VALUES (1, ?, ?, now(), now())
        ON CONFLICT (id) DO UPDATE SET
          default_chat_provider_id = EXCLUDED.default_chat_provider_id,
          default_embedding_provider_id = EXCLUDED.default_embedding_provider_id,
          updated_at = now()
        """)) {
      statement.setString(1, providers.chat().id());
      statement.setString(2, providers.embedding().id());
      statement.executeUpdate();
    }
  }

  private static String value(Map<String, String> env, String name) {
    String value = env.get(name);
    return value == null || value.isBlank() ? null : value;
  }

  private record Providers(Provider chat, Provider embedding) {
    static Providers from(Map<String, Object> baseline) {
      if (baseline == null || !(baseline.get("environment") instanceof Map<?, ?> env)) {
        throw new IllegalArgumentException("基线缺少 environment");
      }
      String chatId = requiredText(env, "defaultChatProvider");
      String embeddingId = requiredText(env, "defaultEmbeddingProvider");
      Provider embedding = Provider.from(env, embeddingId, true);
      Provider chat = chatId.equals(embeddingId) ? embedding : Provider.from(env, chatId, false);
      return new Providers(chat, embedding);
    }

    String chatKey(Map<String, String> env) {
      return key(env, chat, CHAT_KEY, EMBEDDING_KEY);
    }

    String embeddingKey(Map<String, String> env) {
      return key(env, embedding, EMBEDDING_KEY, CHAT_KEY);
    }

    boolean shared() {
      return chat.id().equals(embedding.id());
    }

    private String key(Map<String, String> env, Provider provider, String primary, String other) {
      String key = value(env, primary);
      if (key == null && shared()) {
        key = value(env, other);
      }
      if (key == null && provider.dashscope()) {
        key = value(env, "AI_BAILIAN_API_KEY");
      }
      return key;
    }
  }

  private record Provider(String id, String baseUrl, String model, String embeddingModel,
      Integer dimensions, Double temperature, boolean supportsEmbedding, boolean dashscope) {
    static Provider from(Map<?, ?> env, String id, boolean embedding) {
      String prefix = "provider:" + id + ".";
      String baseUrl = requiredText(env, prefix + "baseUrl");
      URI uri;
      try {
        uri = URI.create(baseUrl);
      } catch (IllegalArgumentException e) {
        throw new IllegalArgumentException("基线 Provider baseUrl 无效");
      }
      boolean https = "https".equalsIgnoreCase(uri.getScheme());
      if (!(https || "http".equalsIgnoreCase(uri.getScheme())) || uri.getHost() == null
          || uri.getUserInfo() != null || uri.getQuery() != null || uri.getFragment() != null) {
        throw new IllegalArgumentException("基线 Provider baseUrl 必须是无凭证的 HTTP(S) 地址");
      }

      String model = requiredText(env, prefix + "model");
      String embeddingModel = (String) env.get(prefix + "embeddingModel");
      Object dimensionValue = env.get(prefix + "embeddingDimensions");
      Object temperatureValue = env.get(prefix + "temperature");
      if (!env.containsKey(prefix + "embeddingDimensions")
          || !env.containsKey(prefix + "embeddingModel")
          || !env.containsKey(prefix + "temperature")) {
        throw new IllegalArgumentException("基线 Provider 快照字段不完整");
      }
      Integer dimensions = null;
      if (dimensionValue instanceof Number number && number.intValue() > 0
          && number.doubleValue() == number.intValue()) {
        dimensions = number.intValue();
      } else if (dimensionValue != null) {
        throw new IllegalArgumentException("基线 Provider embeddingDimensions 无效");
      }
      Double temperature = temperatureValue == null ? null : ((Number) temperatureValue).doubleValue();
      if (!(env.get(prefix + "supportsEmbedding") instanceof Boolean)) {
        throw new IllegalArgumentException("基线 Provider supportsEmbedding 缺失或无效");
      }
      boolean supportsEmbedding = (Boolean) env.get(prefix + "supportsEmbedding");
      if (embedding && (!supportsEmbedding || embeddingModel == null || embeddingModel.isBlank()
          || dimensions == null)) {
        throw new IllegalArgumentException("基线 Embedding Provider 配置不完整");
      }
      return new Provider(id, baseUrl, model, embeddingModel, dimensions, temperature,
          supportsEmbedding, https && "dashscope.aliyuncs.com".equalsIgnoreCase(uri.getHost())
              && (uri.getPort() == -1 || uri.getPort() == 443));
    }
  }

  private static String requiredText(Map<?, ?> values, String name) {
    if (values.get(name) instanceof String text && !text.isBlank()) {
      return text;
    }
    throw new IllegalArgumentException("基线缺少 Provider 标识或必填公开字段");
  }
}

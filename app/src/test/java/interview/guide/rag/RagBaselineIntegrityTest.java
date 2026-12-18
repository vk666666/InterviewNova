package interview.guide.rag;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RagBaselineIntegrityTest {
  private static final String DATASET = "rag-eval/dataset-v1.jsonl";
  private static final Map<String, String> RESOURCE_KEYS = Map.of(
      DATASET, "datasetSha256",
      "rag-eval/fixtures/java-guide.md", "fixtureSha256:java-guide.md",
      "rag-eval/fixtures/project-guide.md", "fixtureSha256:project-guide.md",
      "prompts/knowledgebase-query-system.st", "promptSha256:knowledgebase-query-system.st",
      "prompts/knowledgebase-query-user.st", "promptSha256:knowledgebase-query-user.st",
      "prompts/knowledgebase-query-rewrite.st", "promptSha256:knowledgebase-query-rewrite.st",
      "prompts/knowledgebase-query-rerank.st", "promptSha256:knowledgebase-query-rerank.st");

  @TempDir Path directory;
  private Map<String, Object> environment;
  private Path policy;

  @BeforeEach
  void copyResources() throws IOException, NoSuchAlgorithmException {
    environment = new LinkedHashMap<>();
    MessageDigest digest = MessageDigest.getInstance("SHA-256");
    for (var entry : RESOURCE_KEYS.entrySet()) {
      byte[] bytes = RagBaselineIntegrity.readClasspath(entry.getKey());
      Path copy = directory.resolve(entry.getKey());
      Files.createDirectories(copy.getParent());
      Files.write(copy, bytes);
      String hash = HexFormat.of().formatHex(digest.digest(bytes));
      environment.put(entry.getValue(), DATASET.equals(entry.getKey()) ? hash : hash.substring(0, 16));
    }
    policy = directory.resolve("policy.json");
    Files.writeString(policy, "{\"z\":2,\"a\":1}");
    environment.put("gatePolicySha256", RagHumanReview.hash(Map.of("a", 1, "z", 2)));
  }

  @Test
  @DisplayName("可校验两种合法哈希长度，策略仅改变 JSON 排版和键顺序仍通过")
  void verifiesLegacyPrefixesAndCanonicalPolicy() throws IOException {
    Files.writeString(policy, "{\n  \"a\": 1,\n  \"z\": 2\n}\n");
    assertThat(verify()).containsEntry("status", "PASS").containsEntry("failures", List.of());
  }

  @ParameterizedTest
  @ValueSource(strings = {DATASET, "rag-eval/fixtures/project-guide.md",
      "prompts/knowledgebase-query-system.st", "prompts/knowledgebase-query-rerank.st"})
  @DisplayName("数据、fixture 或打包 prompt 的副本改动一个非换行字节即失败")
  void rejectsChangedResourceBytes(String resource) throws IOException {
    Path copy = directory.resolve(resource);
    byte[] bytes = Files.readAllBytes(copy);
    int index = 0;
    while (bytes[index] < 0x21 || bytes[index] > 0x7e) {
      index++;
    }
    bytes[index] = bytes[index] == 'X' ? (byte) 'Y' : (byte) 'X';
    Files.write(copy, bytes);
    assertFailure(RESOURCE_KEYS.get(resource), "内容哈希不匹配");
  }

  @Test
  @DisplayName("策略字段实际改变即失败")
  void rejectsChangedPolicy() throws IOException {
    Files.writeString(policy, "{\"z\":3,\"a\":1}");
    assertFailure("gatePolicySha256", "内容哈希不匹配");
  }

  @ParameterizedTest
  @ValueSource(strings = {"datasetSha256", "fixtureSha256:java-guide.md",
      "promptSha256:knowledgebase-query-rerank.st", "gatePolicySha256"})
  @DisplayName("每类必需哈希缺失均失败")
  void rejectsMissingHashes(String key) throws IOException {
    environment.remove(key);
    assertFailure(key, "缺失或格式非法");
  }

  @Test
  @DisplayName("拒绝非法长度和无效十六进制，也校验基线列出的额外资源")
  void rejectsMalformedAndAdditionalHashes() throws IOException {
    environment.put("datasetSha256", "a".repeat(17));
    environment.put("gatePolicySha256", "g".repeat(64));
    environment.put("promptSha256:extra.st", "0".repeat(16));
    environment.put("fixtureSha256:extra.md", "0".repeat(16));
    Files.writeString(directory.resolve("rag-eval/fixtures/extra.md"), "fixture");
    Files.writeString(directory.resolve("prompts/extra.st"), "prompt");
    assertThat(verify()).containsEntry("status", "FAIL").containsEntry("failures", List.of(
        "datasetSha256 缺失或格式非法",
        "fixtureSha256:extra.md 内容哈希不匹配",
        "promptSha256:extra.st 内容哈希不匹配",
        "gatePolicySha256 缺失或格式非法"));
  }

  @Test
  @DisplayName("基线文件缺失时 CLI 先落盘失败报告再抛出异常")
  void mainWritesFailureBeforeThrowing() throws IOException {
    Path output = directory.resolve("reports");
    assertThatThrownBy(() -> RagBaselineIntegrity.main(new String[] {
        directory.resolve("missing-baseline.json").toString(), policy.toString(), output.toString()
    })).isInstanceOf(IllegalStateException.class).hasMessageContaining("报告已保存");
    try (var files = Files.list(output)) {
      var reports = files.toList();
      assertThat(reports).hasSize(1);
      assertThat(RagEvalComparison.read(reports.getFirst().toString())).containsEntry("status", "FAIL");
    }
  }

  private Map<String, Object> verify() throws IOException {
    Path baseline = RagEvalComparison.write(directory, "test-baseline",
        Map.of("datasetVersion", DATASET, "environment", environment));
    return RagBaselineIntegrity.verify(baseline, policy.toString(),
        location -> Files.readAllBytes(directory.resolve(location)));
  }

  private void assertFailure(String key, String reason) throws IOException {
    assertThat(verify()).containsEntry("status", "FAIL")
        .containsEntry("failures", List.of(key + " " + reason));
  }
}

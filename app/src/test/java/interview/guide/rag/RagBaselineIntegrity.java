package interview.guide.rag;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.regex.Pattern;
import org.springframework.core.io.ClassPathResource;
import tools.jackson.core.JacksonException;

/** 校验评测基线绑定的原始数据、fixture、prompt 与门禁策略。 */
public final class RagBaselineIntegrity {
  public static final String DEFAULT_BASELINE = "evaluation/baselines/ai-upgrade-baseline.json";
  static final List<String> FIXTURES = List.of("java-guide.md", "project-guide.md");
  static final List<String> PROMPTS = List.of("knowledgebase-query-system.st",
      "knowledgebase-query-user.st", "knowledgebase-query-rewrite.st", "knowledgebase-query-rerank.st");
  private static final Pattern HASH = Pattern.compile("[0-9a-f]{16}|[0-9a-f]{64}");
  private static final Pattern RESOURCE_NAME = Pattern.compile("[A-Za-z0-9_-][A-Za-z0-9_.-]*");

  @FunctionalInterface
  interface ResourceReader {
    byte[] read(String classpathLocation) throws IOException;
  }

  private RagBaselineIntegrity() {
  }

  public static void main(String[] args) throws IOException {
    if (args.length != 0 && args.length != 3) {
      throw new IllegalArgumentException("用法: baseline policy outdir（省略全部参数时使用默认值）");
    }
    Path baseline = Path.of(args.length > 0 ? args[0] : DEFAULT_BASELINE);
    String policy = args.length > 1 ? args[1] : RagQualityGate.POLICY;
    Path outdir = Path.of(args.length > 2 ? args[2] : "app/build/reports/rag-integrity");
    Map<String, Object> report = verify(baseline, policy, RagBaselineIntegrity::readClasspath);
    Path output = RagEvalComparison.write(outdir, "baseline-integrity", report);
    System.out.println(output);
    if (!"PASS".equals(report.get("status"))) {
      throw new IllegalStateException("基线完整性校验失败；报告已保存: " + output);
    }
  }

  static Map<String, Object> verify(Path baselinePath, String policyLocation, ResourceReader reader) {
    List<String> failures = new ArrayList<>();
    try {
      Map<String, Object> baseline = RagEvalComparison.read(baselinePath.toAbsolutePath().toString());
      if (baseline == null) {
        failures.add("baseline 必须是 JSON 对象");
      } else {
        Map<?, ?> environment = baseline.get("environment") instanceof Map<?, ?> map ? map : Map.of();
        verifyDataset(baseline, environment, reader, failures);
        verifyResources(environment, "fixtureSha256:", "rag-eval/fixtures/", FIXTURES, reader, failures);
        verifyResources(environment, "promptSha256:", "prompts/", PROMPTS, reader, failures);
        verifyHash(environment, "gatePolicySha256", () -> {
          Map<String, Object> policy = RagEvalComparison.read(policyLocation);
          if (policy == null || policy.isEmpty()) {
            throw new IOException("policy 必须是非空 JSON 对象");
          }
          return RagHumanReview.hash(policy);
        }, failures);
      }
    } catch (IOException | JacksonException e) {
      failures.add("baseline 读取失败: " + e.getMessage());
    }
    Map<String, Object> result = new LinkedHashMap<>();
    result.put("schemaVersion", "rag-baseline-integrity-v1");
    result.put("baseline", baselinePath.toString());
    result.put("policy", policyLocation);
    result.put("status", failures.isEmpty() ? "PASS" : "FAIL");
    result.put("failures", failures);
    return result;
  }

  private static void verifyDataset(Map<String, Object> baseline, Map<?, ?> environment,
                                    ResourceReader reader, List<String> failures) {
    verifyHash(environment, "datasetSha256", () -> {
      if (!(baseline.get("datasetVersion") instanceof String location) || location.isBlank()) {
        throw new IOException("缺少 datasetVersion");
      }
      return sha256(readDataset(location, reader));
    }, failures);
  }

  static byte[] readDataset(String location, ResourceReader reader) throws IOException {
    if (location.startsWith("rag-eval/")) {
      return reader.read(location);
    }
    return Files.readAllBytes(Path.of(location));
  }

  static byte[] readClasspath(String location) throws IOException {
    try (var input = new ClassPathResource(location).getInputStream()) {
      return input.readAllBytes();
    }
  }

  private static void verifyResources(Map<?, ?> environment, String prefix, String directory,
                                      List<String> required, ResourceReader reader, List<String> failures) {
    var names = new TreeSet<>(required);
    for (Object key : environment.keySet()) {
      if (key instanceof String name && name.startsWith(prefix)) {
        names.add(name.substring(prefix.length()));
      }
    }
    for (String name : names) {
      if (!RESOURCE_NAME.matcher(name).matches()) {
        failures.add(prefix + name + " 资源名非法");
      } else {
        verifyHash(environment, prefix + name, () -> sha256(reader.read(directory + name)), failures);
      }
    }
  }

  @FunctionalInterface
  private interface HashSource {
    String read() throws IOException;
  }

  private static void verifyHash(Map<?, ?> environment, String key, HashSource source,
                                 List<String> failures) {
    Object expected = environment.get(key);
    if (!(expected instanceof String value) || !HASH.matcher(value).matches()) {
      failures.add(key + " 缺失或格式非法");
      return;
    }
    try {
      if (!source.read().startsWith(value)) {
        failures.add(key + " 内容哈希不匹配");
      }
    } catch (IOException | JacksonException | IllegalArgumentException e) {
      failures.add(key + " 读取失败: " + e.getMessage());
    }
  }

  static String sha256(byte[] bytes) {
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("JDK 不支持 SHA-256", e);
    }
  }
}

package interview.guide.rag;

import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

/** 对 diagnostic 门禁报告执行 CI 语义校验。 */
public final class RagCiGateCheck {
  private static final Set<String> ALLOWED = Set.of("PASS", "INCOMPLETE", "REPORT_ONLY");
  private static final JsonMapper MAPPER = JsonMapper.builder()
      .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
      .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
      .build();

  private RagCiGateCheck() {
  }

  public static void main(String[] args) {
    if (args.length != 1) {
      throw new IllegalArgumentException("用法: gate-report.json");
    }
    Path path = Path.of(args[0]).toAbsolutePath();
    validate(MAPPER.readValue(path.toFile(), Map.class));
    System.out.println(path);
  }

  static void validate(Map<?, ?> report) {
    if (report == null || !Boolean.TRUE.equals(report.get("executionPassed"))) {
      throw new IllegalStateException("gate executionPassed 必须为 true");
    }
    if (!(report.get("checks") instanceof Map<?, ?> checks) || checks.isEmpty()) {
      throw new IllegalStateException("gate checks 不能为空");
    }
    for (var entry : checks.entrySet()) {
      if (!(entry.getKey() instanceof String name) || name.isBlank()
          || !(entry.getValue() instanceof Map<?, ?> check)
          || !(check.get("status") instanceof String status) || !ALLOWED.contains(status)) {
        throw new IllegalStateException("gate check 非法或失败: " + entry.getKey());
      }
    }
  }
}

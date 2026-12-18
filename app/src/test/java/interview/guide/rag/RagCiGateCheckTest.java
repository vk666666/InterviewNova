package interview.guide.rag;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.core.JacksonException;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RagCiGateCheckTest {
  @TempDir Path directory;

  @Test
  @DisplayName("CI 接受执行成功且仅有 PASS、INCOMPLETE、REPORT_ONLY 的诊断报告")
  void acceptsNonFailingChecks() throws IOException {
    Path report = write("""
        {"executionPassed":true,"qualityStatus":"INCOMPLETE","checks":{
          "execution":{"status":"PASS"},"review":{"status":"INCOMPLETE"},
          "performanceAndCost":{"status":"REPORT_ONLY"}
        }}
        """);
    assertThatCode(() -> RagCiGateCheck.main(new String[] {report.toString()})).doesNotThrowAnyException();
  }

  @ParameterizedTest
  @ValueSource(strings = {"{}", "null", """
      {"executionPassed":false,"checks":{"execution":{"status":"PASS"}}}
      """, """
      {"executionPassed":"true","checks":{"execution":{"status":"PASS"}}}
      """, """
      {"executionPassed":true}
      """, """
      {"executionPassed":true,"checks":{}}
      """, """
      {"executionPassed":true,"checks":[]}
      """, """
      {"executionPassed":true,"checks":{"retrieval":{"status":"FAIL"}}}
      """, """
      {"executionPassed":true,"checks":{"retrieval":{"status":"UNKNOWN"}}}
      """, """
      {"executionPassed":true,"checks":{"retrieval":{}}}
      """, """
      {"executionPassed":true,"checks":{"retrieval":"PASS"}}
      """})
  @DisplayName("CI 拒绝失败、未知状态及缺少必需字段的报告")
  void rejectsInvalidReports(String json) throws IOException {
    Path report = write(json);
    assertThatThrownBy(() -> RagCiGateCheck.main(new String[] {report.toString()}))
        .isInstanceOf(IllegalStateException.class);
  }

  @ParameterizedTest
  @ValueSource(strings = {"{", """
      {"executionPassed":true,"checks":{"execution":{"status":"FAIL","status":"PASS"}}}
      """, """
      {"executionPassed":true,"checks":{"execution":{"status":"PASS"}}} {}
      """})
  @DisplayName("CI 拒绝语法错误、重复字段或有额外内容的 JSON")
  void rejectsInvalidJson(String json) throws IOException {
    Path report = write(json);
    assertThatThrownBy(() -> RagCiGateCheck.main(new String[] {report.toString()}))
        .isInstanceOf(JacksonException.class);
  }

  private Path write(String json) throws IOException {
    return Files.writeString(directory.resolve("gate-report.json"), json);
  }
}

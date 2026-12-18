package interview.guide.rag;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

class RagEvalProvenanceTest {

  @TempDir
  Path repository;

  @Test
  @Timeout(20)
  @DisplayName("大量未跟踪文件的 Git 输出超过管道缓冲区时仍可完成来源快照")
  void drainsLargeGitOutputBeforeWaiting() throws Exception {
    Process init = new ProcessBuilder("git", "init", "--quiet")
        .directory(repository.toFile()).start();
    assertThat(init.waitFor(10, TimeUnit.SECONDS)).isTrue();
    assertThat(init.exitValue()).isZero();
    for (int i = 0; i < 1000; i++) {
      Files.createFile(repository.resolve("sample-%04d-".formatted(i) + "a".repeat(100) + ".txt"));
    }

    String status = RagEvalProvenance.git(repository, "status", "--porcelain", "--untracked-files=all");

    assertThat(status.length()).isGreaterThan(100_000);
    assertThat(status.lines().count()).isEqualTo(1000);
    assertThat(status).contains("sample-0000-", "sample-0999-");
  }
}

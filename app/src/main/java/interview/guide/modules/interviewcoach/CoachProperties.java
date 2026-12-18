package interview.guide.modules.interviewcoach;

import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.Min;
import java.time.Duration;
import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;
import org.springframework.validation.annotation.Validated;

@Data
@Component
@Validated
@ConfigurationProperties(prefix = "app.ai.coach")
public class CoachProperties {

  @Min(1)
  private int maxRounds = 6;

  private Duration timeout = Duration.ofSeconds(120);

  @Min(1)
  private long maxTokens = 100_000;

  @AssertTrue(message = "AI 复盘超时必须大于 0 且可转换为纳秒")
  public boolean isTimeoutValid() {
    return timeout != null && !timeout.isZero() && !timeout.isNegative()
        && timeout.compareTo(Duration.ofNanos(Long.MAX_VALUE)) <= 0;
  }
}

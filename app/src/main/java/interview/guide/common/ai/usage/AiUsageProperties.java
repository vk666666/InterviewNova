package interview.guide.common.ai.usage;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * AI 用量计量、成本与配额配置。
 */
@Data
@Component
@ConfigurationProperties(prefix = "app.ai.usage")
public class AiUsageProperties {

  /**
   * 是否启用用量计量（关闭后不写库、不校验配额）。
   */
  private boolean enabled = true;

  /**
   * 流式调用是否请求服务端返回 usage（stream_options.include_usage）。
   */
  private boolean streamUsageEnabled = true;

  /**
   * 模型价格表（CNY / 每百万 token），key 为模型名或前缀；未知模型 cost 记为 null。
   */
  private Map<String, ModelPricing> pricing = new LinkedHashMap<>();

  private Quota quota = new Quota();

  @Data
  public static class ModelPricing {
    private BigDecimal promptPer1m;
    private BigDecimal completionPer1m;

    public void setPromptPer1m(BigDecimal promptPer1m) {
      this.promptPer1m = requireNonNegative(promptPer1m, "promptPer1m");
    }

    public void setCompletionPer1m(BigDecimal completionPer1m) {
      this.completionPer1m = requireNonNegative(completionPer1m, "completionPer1m");
    }

    private static BigDecimal requireNonNegative(BigDecimal value, String name) {
      if (value != null && value.signum() < 0) {
        throw new IllegalArgumentException(name + " must not be negative");
      }
      return value;
    }
  }

  @Data
  public static class Quota {
    private boolean enabled = true;

    /**
     * 单用户每日 token 上限；null 表示不限制。
     */
    private Long dailyTokensPerUser = 2_000_000L;

    /**
     * 单用户每日费用上限（CNY）；null 表示不限制。
     */
    private BigDecimal dailyCostCnyPerUser;
  }
}

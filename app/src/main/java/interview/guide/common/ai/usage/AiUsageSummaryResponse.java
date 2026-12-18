package interview.guide.common.ai.usage;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.math.BigDecimal;
import java.util.List;

public record AiUsageSummaryResponse(
    boolean enabled,
    String from,
    String to,
    List<DailyUsage> daily,
    QuotaStatus quota) {

  @JsonInclude(JsonInclude.Include.ALWAYS)
  public record DailyUsage(
      String date,
      long calls,
      long failedCalls,
      Long promptTokens,
      Long completionTokens,
      Long totalTokens,
      BigDecimal costCny,
      long missingUsageCalls,
      long unpricedCalls) {
  }

  @JsonInclude(JsonInclude.Include.ALWAYS)
  public record QuotaStatus(
      boolean enabled,
      Long dailyTokensPerUser,
      BigDecimal dailyCostCnyPerUser,
      Long usedTokensToday,
      BigDecimal usedCostCnyToday,
      Long remainingTokensToday,
      BigDecimal remainingCostCnyToday) {
  }
}

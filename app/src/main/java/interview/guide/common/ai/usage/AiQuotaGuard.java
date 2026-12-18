package interview.guide.common.ai.usage;

import interview.guide.common.exception.BusinessException;
import interview.guide.common.exception.ErrorCode;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;

/**
 * 调用前配额校验：按登录用户统计当日用量，达到上限直接拒绝。
 *
 * <p>后台异步任务没有请求上下文（userId 为空），只计量不拦截。
 */
@Slf4j
@Component
public class AiQuotaGuard {

  private static final String METRIC_QUOTA_REJECTED = "app.ai.usage.quota.rejected";

  private final AiUsageProperties properties;
  private final AiUsageQueryService queryService;
  private final MeterRegistry meterRegistry;

  public AiQuotaGuard(
    AiUsageProperties properties,
    AiUsageQueryService queryService,
    ObjectProvider<MeterRegistry> meterRegistryProvider
  ) {
    this.properties = properties;
    this.queryService = queryService;
    this.meterRegistry = meterRegistryProvider != null ? meterRegistryProvider.getIfAvailable() : null;
  }

  public void checkBeforeCall() {
    checkUserQuota(AiCallContext.userId());
  }

  public void checkUserQuota(Long userId) {
    String reason = exceededReason(userId);
    if (reason == null) {
      return;
    }
    if (meterRegistry != null) {
      try {
        meterRegistry.counter(METRIC_QUOTA_REJECTED, "reason", reason).increment();
      } catch (RuntimeException error) {
        log.warn("记录 AI 配额拒绝指标失败: reason={}", reason, error);
      }
    }
    throw new BusinessException(ErrorCode.AI_USAGE_QUOTA_EXCEEDED);
  }

  public boolean isExceeded(Long userId) {
    return exceededReason(userId) != null;
  }

  private String exceededReason(Long userId) {
    AiUsageProperties.Quota quota = properties.getQuota();
    if (userId == null || !properties.isEnabled() || quota == null || !quota.isEnabled()) {
      return null;
    }
    Long tokenLimit = quota.getDailyTokensPerUser();
    BigDecimal costLimit = quota.getDailyCostCnyPerUser();
    if (tokenLimit == null && costLimit == null) {
      return null;
    }
    AiUsageQueryService.DailyTotals totals = queryService.todayTotals(userId);
    if (tokenLimit != null && totals.totalTokens() >= tokenLimit) {
      return "tokens";
    }
    if (costLimit != null && totals.costCny() != null
        && totals.costCny().compareTo(costLimit) >= 0) {
      return "cost";
    }
    return null;
  }
}

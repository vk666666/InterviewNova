package interview.guide.common.ai.usage;

import interview.guide.common.exception.BusinessException;
import interview.guide.common.exception.ErrorCode;
import interview.guide.common.ai.usage.AiUsageSummaryResponse.DailyUsage;
import interview.guide.common.ai.usage.AiUsageSummaryResponse.QuotaStatus;
import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * AI 用量查询，按日汇总记录并提供当日配额用量。
 */
@Service
@RequiredArgsConstructor
public class AiUsageQueryService {

  private static final int DEFAULT_DAYS = 7;
  private static final int MAX_DAYS = 366;

  private final JdbcTemplate jdbcTemplate;
  private final AiUsageProperties properties;

  public record DailyTotals(long totalTokens, BigDecimal costCny) {
  }

  /**
   * 配额守卫只校验已记录的 token 和费用。
   */
  public DailyTotals todayTotals(Long userId) {
    if (!properties.isEnabled() || userId == null) {
      return new DailyTotals(0L, BigDecimal.ZERO);
    }
    LocalDate today = LocalDate.now();
    return jdbcTemplate.queryForObject("""
        SELECT COALESCE(SUM(total_tokens), 0) AS tokens, COALESCE(SUM(cost_cny), 0) AS cost
        FROM ai_usage_event
        WHERE user_id = ? AND created_at >= ? AND created_at < ?
        """,
        (rs, rowNum) -> new DailyTotals(rs.getLong("tokens"), rs.getBigDecimal("cost")),
        userId, startOfDay(today), startOfDay(today.plusDays(1)));
  }

  public AiUsageSummaryResponse summary(Long userId, LocalDate from, LocalDate to) {
    LocalDate today = LocalDate.now();
    LocalDate end = to == null ? today : to;
    LocalDate start = from == null ? end.minusDays(DEFAULT_DAYS - 1) : from;
    if (start.isAfter(end)) {
      throw new BusinessException(ErrorCode.BAD_REQUEST, "开始日期不能晚于结束日期");
    }
    if (ChronoUnit.DAYS.between(start, end) >= MAX_DAYS) {
      throw new BusinessException(ErrorCode.BAD_REQUEST, "查询区间不能超过 366 天");
    }

    boolean enabled = properties.isEnabled();
    if (!enabled) {
      return new AiUsageSummaryResponse(false, start.toString(), end.toString(),
          List.of(), quotaStatus(false, null, null));
    }

    Map<LocalDate, DailyUsage> usageByDate = queryDaily(userId, start, end, today);
    List<DailyUsage> daily = start.datesUntil(end.plusDays(1))
        .map(day -> usageByDate.getOrDefault(day, emptyDay(day)))
        .toList();
    DailyUsage todayUsage = usageByDate.getOrDefault(today, emptyDay(today));
    return new AiUsageSummaryResponse(true, start.toString(), end.toString(), daily,
        quotaStatus(true, todayUsage.totalTokens(), todayUsage.costCny()));
  }

  private Map<LocalDate, DailyUsage> queryDaily(
      Long userId, LocalDate from, LocalDate to, LocalDate today) {
    return jdbcTemplate.query("""
        SELECT CAST(created_at AS DATE) AS usage_date,
            COUNT(*) AS calls,
            COUNT(*) FILTER (WHERE success = FALSE) AS failed_calls,
            CASE WHEN COUNT(prompt_tokens) = COUNT(*) THEN SUM(prompt_tokens) END AS prompt_tokens,
            CASE WHEN COUNT(completion_tokens) = COUNT(*)
                THEN SUM(completion_tokens) END AS completion_tokens,
            CASE WHEN COUNT(total_tokens) = COUNT(*) THEN SUM(total_tokens) END AS total_tokens,
            CASE WHEN COUNT(cost_cny) = COUNT(*) THEN SUM(cost_cny) END AS cost_cny,
            COUNT(*) FILTER (WHERE prompt_tokens IS NULL OR completion_tokens IS NULL
                OR total_tokens IS NULL) AS missing_usage_calls,
            COUNT(*) - COUNT(cost_cny) AS unpriced_calls
        FROM ai_usage_event
        WHERE user_id = ? AND ((created_at >= ? AND created_at < ?)
            OR (created_at >= ? AND created_at < ?))
        GROUP BY CAST(created_at AS DATE)
        """,
        rs -> {
          Map<LocalDate, DailyUsage> results = new HashMap<>();
          while (rs.next()) {
            LocalDate day = rs.getObject("usage_date", LocalDate.class);
            results.put(day, new DailyUsage(day.toString(), rs.getLong("calls"),
                rs.getLong("failed_calls"), rs.getObject("prompt_tokens", Long.class),
                rs.getObject("completion_tokens", Long.class),
                rs.getObject("total_tokens", Long.class), rs.getBigDecimal("cost_cny"),
                rs.getLong("missing_usage_calls"), rs.getLong("unpriced_calls")));
          }
          return results;
        },
        userId, startOfDay(from), startOfDay(to.plusDays(1)),
        startOfDay(today), startOfDay(today.plusDays(1)));
  }

  private QuotaStatus quotaStatus(boolean usageEnabled, Long usedTokens, BigDecimal usedCost) {
    AiUsageProperties.Quota quota = properties.getQuota();
    boolean enabled = usageEnabled && quota != null && quota.isEnabled();
    Long tokenLimit = quota == null ? null : quota.getDailyTokensPerUser();
    BigDecimal costLimit = quota == null ? null : quota.getDailyCostCnyPerUser();
    Long remainingTokens = enabled && tokenLimit != null && usedTokens != null
        ? Math.max(0L, tokenLimit - usedTokens) : null;
    BigDecimal remainingCost = enabled && costLimit != null && usedCost != null
        ? costLimit.subtract(usedCost).max(BigDecimal.ZERO) : null;
    return new QuotaStatus(enabled, tokenLimit, costLimit, usedTokens, usedCost,
        remainingTokens, remainingCost);
  }

  private static DailyUsage emptyDay(LocalDate day) {
    return new DailyUsage(day.toString(), 0, 0, 0L, 0L, 0L, BigDecimal.ZERO, 0, 0);
  }

  private static Timestamp startOfDay(LocalDate day) {
    return Timestamp.valueOf(day.atStartOfDay());
  }
}

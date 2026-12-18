package interview.guide.common.ai.usage;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

import interview.guide.common.exception.BusinessException;
import interview.guide.common.exception.ErrorCode;
import interview.guide.common.ai.usage.AiUsageSummaryResponse.DailyUsage;
import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabase;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseBuilder;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseType;

class AiUsageQueryServiceTest {

  private static final long USER_ID = 42L;
  private final AiUsageProperties properties = new AiUsageProperties();

  @Nested
  class DatabaseQueries {

    private EmbeddedDatabase database;
    private JdbcTemplate jdbc;
    private AiUsageQueryService service;
    private LocalDate today;

    @BeforeEach
    void setUp() {
      database = new EmbeddedDatabaseBuilder()
          .generateUniqueName(true)
          .setType(EmbeddedDatabaseType.H2)
          .addScript("classpath:db/migration/V20261218.1__add_ai_usage_event.sql")
          .build();
      jdbc = new JdbcTemplate(database);
      service = new AiUsageQueryService(jdbc, properties);
      today = LocalDate.now();
    }

    @AfterEach
    void tearDown() {
      database.shutdown();
    }

    @Test
    @DisplayName("仅汇总当前用户的区间记录，缺项按字段返回空值，无调用日期补零")
    void filtersUserAndPreservesPartialUsage() {
      LocalDate first = today.minusDays(3);
      LocalDate missing = first.plusDays(1);
      LocalDate last = first.plusDays(2);
      insert(USER_ID, first.atStartOfDay(), 3, 5, 8, "0.10", true);
      insert(USER_ID, first.atTime(12, 0), 7, null, null, null, false);
      insert(USER_ID, first.atTime(13, 0), 0, 0, 0, "0", true);
      insert(USER_ID, last.atTime(12, 0), 0, 0, 0, "0", true);
      insert(77L, first.atTime(12, 0), 30, 50, 80, "1.00", false);
      insert(null, first.atTime(12, 0), 30, 50, 80, "1.00", false);
      insert(USER_ID, first.atStartOfDay().minusSeconds(1), 30, 50, 80, "1.00", false);

      var summary = service.summary(USER_ID, first, last);

      assertThat(summary.daily()).hasSize(3);
      var partial = summary.daily().getFirst();
      assertThat(partial).isEqualTo(
          new DailyUsage(first.toString(), 3, 1, 10L, null, null, null, 1, 1));
      assertThat(summary.daily().get(1)).isEqualTo(
          new DailyUsage(missing.toString(), 0, 0, 0L, 0L, 0L, BigDecimal.ZERO, 0, 0));
      var knownZero = summary.daily().getLast();
      assertThat(knownZero.calls()).isEqualTo(1);
      assertThat(knownZero.totalTokens()).isZero();
      assertThat(knownZero.costCny()).isZero();
    }

    @Test
    @DisplayName("历史筛选区间外的今日用量仍计入配额，已知的超额余量为零")
    void reportsTodayQuotaSeparately() {
      properties.getQuota().setDailyTokensPerUser(100L);
      properties.getQuota().setDailyCostCnyPerUser(new BigDecimal("1.00"));
      LocalDate yesterday = today.minusDays(1);
      insert(USER_ID, yesterday.atTime(12, 0), 100, 100, 200, "2.00", true);
      insert(USER_ID, today.atStartOfDay(), 6, 4, 10, "0.25", true);
      insert(77L, today.atTime(12, 0), 50, 80, 130, "5.00", true);
      insert(USER_ID, today.plusDays(1).atStartOfDay(), 50, 80, 130, "5.00", true);

      var summary = service.summary(USER_ID, yesterday, yesterday);

      assertThat(summary.daily()).singleElement().satisfies(day -> {
        assertThat(day.date()).isEqualTo(yesterday.toString());
        assertThat(day.totalTokens()).isEqualTo(200L);
      });
      assertThat(summary.quota().enabled()).isTrue();
      assertThat(summary.quota().usedTokensToday()).isEqualTo(10L);
      assertThat(summary.quota().usedCostCnyToday()).isEqualByComparingTo("0.25");
      assertThat(summary.quota().remainingTokensToday()).isEqualTo(90L);
      assertThat(summary.quota().remainingCostCnyToday()).isEqualByComparingTo("0.75");

      properties.getQuota().setDailyTokensPerUser(5L);
      properties.getQuota().setDailyCostCnyPerUser(new BigDecimal("0.20"));
      var overQuota = service.summary(USER_ID, yesterday, yesterday).quota();
      assertThat(overQuota.remainingTokensToday()).isZero();
      assertThat(overQuota.remainingCostCnyToday()).isZero();
    }

    @Test
    @DisplayName("今日缺失值使对外用量与余量未知，内部守卫仍获得已知部分")
    void exposesUnknownQuotaButRetainsKnownTotals() {
      properties.getQuota().setDailyCostCnyPerUser(BigDecimal.ONE);
      insert(USER_ID, today.atStartOfDay(), 1, 2, 3, "0.10", true);
      insert(USER_ID, today.atTime(12, 0), null, null, null, null, false);

      var quota = service.summary(USER_ID, today, today).quota();
      assertThat(quota.usedTokensToday()).isNull();
      assertThat(quota.usedCostCnyToday()).isNull();
      assertThat(quota.remainingTokensToday()).isNull();
      assertThat(quota.remainingCostCnyToday()).isNull();

      var totals = service.todayTotals(USER_ID);
      assertThat(totals.totalTokens()).isEqualTo(3L);
      assertThat(totals.costCny()).isEqualByComparingTo("0.10");
    }

    @Test
    @DisplayName("未定价只影响费用配额，关闭配额时仍查询计量数据")
    void keepsTokenQuotaKnownWhenOnlyCostIsMissing() {
      properties.getQuota().setDailyTokensPerUser(100L);
      properties.getQuota().setDailyCostCnyPerUser(BigDecimal.ONE);
      insert(USER_ID, today.atTime(12, 0), 2, 3, 5, null, true);

      var summary = service.summary(USER_ID, today, today);
      assertThat(summary.daily()).singleElement().satisfies(day -> {
        assertThat(day.missingUsageCalls()).isZero();
        assertThat(day.unpricedCalls()).isEqualTo(1L);
      });
      assertThat(summary.quota().usedTokensToday()).isEqualTo(5L);
      assertThat(summary.quota().remainingTokensToday()).isEqualTo(95L);
      assertThat(summary.quota().remainingCostCnyToday()).isNull();

      properties.getQuota().setEnabled(false);
      var withoutQuota = service.summary(USER_ID, today, today);
      assertThat(withoutQuota.enabled()).isTrue();
      assertThat(withoutQuota.quota().enabled()).isFalse();
      assertThat(withoutQuota.quota().usedTokensToday()).isEqualTo(5L);
      assertThat(withoutQuota.quota().remainingTokensToday()).isNull();
    }

    @Test
    @DisplayName("缺省日期使用七天含结束日，仅给开始日期时结束于今日")
    void defaultsDates() {
      assertRange(service.summary(USER_ID, null, null).daily(), today.minusDays(6), today, 7);
      LocalDate end = today.minusDays(10);
      var withEnd = service.summary(USER_ID, null, end);
      assertRange(withEnd.daily(), end.minusDays(6), end, 7);
      assertThat(withEnd.quota().usedTokensToday()).isZero();
      assertThat(withEnd.quota().usedCostCnyToday()).isZero();
      assertRange(service.summary(USER_ID, today.minusDays(2), null).daily(),
          today.minusDays(2), today, 3);
    }

    @Test
    @DisplayName("接受恰好 366 个自然日")
    void acceptsMaximumRange() {
      LocalDate oldest = today.minusDays(365);
      var summary = service.summary(USER_ID, oldest, today);
      assertRange(summary.daily(), oldest, today, 366);
    }

    private void insert(Long userId, LocalDateTime time, Integer prompt, Integer completion,
        Integer total, String cost, boolean success) {
      jdbc.update("""
          INSERT INTO ai_usage_event
              (user_id, created_at, prompt_tokens, completion_tokens, total_tokens, cost_cny, success)
          VALUES (?, ?, ?, ?, ?, ?, ?)
          """,
          userId, Timestamp.valueOf(time), prompt, completion, total,
          cost == null ? null : new BigDecimal(cost), success);
    }

    private void assertRange(List<DailyUsage> days, LocalDate from, LocalDate to,
        int size) {
      assertThat(days).hasSize(size);
      assertThat(days.getFirst().date()).isEqualTo(from.toString());
      assertThat(days.getLast().date()).isEqualTo(to.toString());
    }
  }

  @Test
  @DisplayName("拒绝倒置或超过 366 天的区间，校验失败时不查库")
  void rejectsInvalidRanges() {
    var jdbc = mock(JdbcTemplate.class);
    var service = new AiUsageQueryService(jdbc, properties);
    LocalDate end = LocalDate.of(2026, 12, 17);

    assertThatThrownBy(() -> service.summary(USER_ID, end.plusDays(1), end))
        .isInstanceOfSatisfying(BusinessException.class,
            e -> assertThat(e.getCode()).isEqualTo(ErrorCode.BAD_REQUEST.getCode()));
    assertThatThrownBy(() -> service.summary(USER_ID, end.minusDays(366), end))
        .isInstanceOfSatisfying(BusinessException.class,
            e -> assertThat(e.getCode()).isEqualTo(ErrorCode.BAD_REQUEST.getCode()));
    verifyNoInteractions(jdbc);
  }

  @Test
  @DisplayName("关闭计量时返回关闭状态与空日序列，两个查询入口均不查库")
  void skipsDatabaseWhenDisabled() {
    var jdbc = mock(JdbcTemplate.class);
    var service = new AiUsageQueryService(jdbc, properties);
    properties.setEnabled(false);
    LocalDate end = LocalDate.of(2026, 12, 17);

    var summary = service.summary(USER_ID, null, end);
    assertThat(summary.enabled()).isFalse();
    assertThat(summary.from()).isEqualTo("2026-12-11");
    assertThat(summary.to()).isEqualTo("2026-12-17");
    assertThat(summary.daily()).isEmpty();
    assertThat(summary.quota().enabled()).isFalse();
    assertThat(summary.quota().usedTokensToday()).isNull();
    assertThat(summary.quota().usedCostCnyToday()).isNull();
    assertThat(summary.quota().remainingTokensToday()).isNull();
    assertThat(summary.quota().remainingCostCnyToday()).isNull();
    assertThat(service.todayTotals(USER_ID))
        .isEqualTo(new AiUsageQueryService.DailyTotals(0L, BigDecimal.ZERO));
    verifyNoInteractions(jdbc);
  }
}

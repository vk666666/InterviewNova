package interview.guide.common.ai.usage;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import interview.guide.common.exception.BusinessException;
import interview.guide.common.exception.ErrorCode;
import io.micrometer.core.instrument.MeterRegistry;
import java.math.BigDecimal;
import java.time.Duration;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.dao.DataAccessResourceFailureException;
import reactor.test.StepVerifier;
import reactor.util.context.Context;

class AiQuotaGuardTest {

  private final AiUsageProperties properties = new AiUsageProperties();
  private final AiUsageQueryService query = mock(AiUsageQueryService.class);

  @Test
  @DisplayName("关闭计量、匿名调用或无上限时不查询配额")
  void skipsQuotaQueriesWhenNotApplicable() {
    var guard = new AiQuotaGuard(properties, query, null);
    guard.checkUserQuota(null);
    properties.setEnabled(false);
    guard.checkUserQuota(1L);
    properties.setEnabled(true);
    properties.getQuota().setDailyTokensPerUser(null);
    guard.checkUserQuota(1L);
    verifyNoInteractions(query);
  }

  @Test
  @DisplayName("已知用量达到上限时拒绝，指标异常不改变业务错误码")
  void rejectsAtLimitEvenIfMetricFails() {
    MeterRegistry meters = mock(MeterRegistry.class);
    when(meters.counter("app.ai.usage.quota.rejected", "reason", "cost"))
        .thenThrow(new IllegalStateException("meter failed"));
    var beans = new StaticListableBeanFactory();
    beans.addBean("meters", meters);
    var guard = new AiQuotaGuard(properties, query, beans.getBeanProvider(MeterRegistry.class));
    properties.getQuota().setDailyCostCnyPerUser(BigDecimal.TEN);
    when(query.todayTotals(1L)).thenReturn(new AiUsageQueryService.DailyTotals(7, null),
        new AiUsageQueryService.DailyTotals(7, BigDecimal.TEN));

    assertThatCode(() -> guard.checkUserQuota(1L)).doesNotThrowAnyException();
    assertThatThrownBy(() -> guard.checkUserQuota(1L))
        .isInstanceOfSatisfying(BusinessException.class,
            error -> assertThat(error.getCode()).isEqualTo(ErrorCode.AI_USAGE_QUOTA_EXCEEDED.getCode()));
  }

  @Test
  @DisplayName("配额检查基于已入账用量，达到 token 上限后拒绝")
  void checksCommittedTokenTotalsWithoutReservation() {
    var guard = new AiQuotaGuard(properties, query, null);
    properties.getQuota().setDailyTokensPerUser(10L);
    when(query.todayTotals(1L)).thenReturn(new AiUsageQueryService.DailyTotals(9, null),
        new AiUsageQueryService.DailyTotals(9, null),
        new AiUsageQueryService.DailyTotals(10, null));

    assertThatCode(() -> guard.checkUserQuota(1L)).doesNotThrowAnyException();
    assertThatCode(() -> guard.checkUserQuota(1L)).doesNotThrowAnyException();
    assertThatThrownBy(() -> guard.checkUserQuota(1L))
        .isInstanceOfSatisfying(BusinessException.class,
            error -> assertThat(error.getCode()).isEqualTo(ErrorCode.AI_USAGE_QUOTA_EXCEEDED.getCode()));
  }

  @Test
  @DisplayName("流式配额查询故障原样交付，校验用 Reactor 用户且模型未被调用")
  void preservesOriginalQuotaQueryFailure() {
    var guard = new AiQuotaGuard(properties, query, null);
    var failure = new DataAccessResourceFailureException("database unavailable");
    when(query.todayTotals(4L)).thenThrow(failure);
    ChatModel delegate = mock(ChatModel.class);
    AiUsageRecorder recorder = mock(AiUsageRecorder.class);
    var model = new UsageAccountingChatModel(delegate, recorder, guard, "p", "model");
    var snapshot = new AiCallContext.Snapshot(4L, "chat", null);
    Prompt prompt = new Prompt("hello");

    try (var ignored = AiCallContext.withSnapshot(snapshot)) {
      assertThatThrownBy(() -> model.call(prompt)).isSameAs(failure);
    }
    StepVerifier.create(model.stream(prompt)
            .contextWrite(Context.of(AiCallContext.REACTOR_CONTEXT_KEY, snapshot)))
        .expectErrorSatisfies(error -> assertThat(error).isSameAs(failure))
        .verify(Duration.ofSeconds(5));
    verifyNoInteractions(delegate, recorder);
  }
}

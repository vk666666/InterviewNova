package interview.guide.common.ai.usage;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationHandler;
import io.micrometer.observation.ObservationRegistry;
import io.micrometer.tracing.Span;
import io.micrometer.tracing.TraceContext;
import io.micrometer.tracing.Tracer;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.metadata.DefaultUsage;
import org.springframework.ai.chat.metadata.EmptyUsage;
import org.springframework.ai.chat.metadata.Usage;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabase;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseBuilder;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseType;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

class AiUsageRecorderTest {

  private final AiUsageProperties properties = new AiUsageProperties();
  private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
  private final List<AiUsageEvent> events = new ArrayList<>();
  private final StaticListableBeanFactory beans = new StaticListableBeanFactory();

  AiUsageRecorderTest() {
    beans.addBean("meters", meters);
  }

  @AfterEach
  void closeMeters() {
    meters.close();
  }

  @Test
  @DisplayName("空用量和缺分项保持未知，显式总量、完整分项和真实零值保留")
  void distinguishesMissingUsageFromReportedZero() {
    properties.getPricing().put("model", pricing("1", "2"));
    AiUsageRecorder recorder = recorder(null, null);

    record(recorder, new EmptyUsage());
    record(recorder, usage(3, null));
    record(recorder, usage(null, null));
    record(recorder, new PartialUsage(null, 8) {
      @Override
      public Integer getTotalTokens() {
        return 21;
      }
    });
    record(recorder, usage(3, 4));
    record(recorder, new DefaultUsage(0, 0));

    assertThat(events).extracting(AiUsageEvent::promptTokens)
        .containsExactly(null, 3, null, null, 3, 0);
    assertThat(events).extracting(AiUsageEvent::completionTokens)
        .containsExactly(null, null, null, 8, 4, 0);
    assertThat(events).extracting(AiUsageEvent::totalTokens)
        .containsExactly(null, null, null, 21, 7, 0);
    assertThat(events).extracting(AiUsageEvent::costCny)
        .containsExactly(null, null, null, null, new BigDecimal("0.000011"),
            new BigDecimal("0.000000"));
  }

  @Test
  @DisplayName("价格取精确匹配或不限分隔符的最长前缀，价格缺项时费用未知")
  void selectsLongestPricePrefixAndRequiresBothPrices() {
    var shorter = pricing("1", "2");
    var longer = pricing("3", "4");
    var partial = pricing("5", null);
    properties.getPricing().put("model", shorter);
    properties.getPricing().put("model-pro", longer);
    properties.getPricing().put("model-pro-exact", partial);
    AiUsageRecorder recorder = recorder(null, null);

    assertThat(recorder.pricingFor("model")).contains(shorter);
    assertThat(recorder.pricingFor("model-pro2026")).contains(longer);
    assertThat(recorder.pricingFor("model-pro-exact")).contains(partial);
    assertThat(recorder.estimateCost("model-pro2026", 10, 5)).isEqualByComparingTo("0.000050");
    assertThat(recorder.estimateCost("model-pro-exact", 10, 0)).isNull();
    assertThat(recorder.estimateCost("unknown", 10, 5)).isNull();

    var empty = new AiUsageProperties.ModelPricing();
    assertThat(empty.getPromptPer1m()).isNull();
    assertThat(empty.getCompletionPer1m()).isNull();
    assertThatThrownBy(() -> empty.setPromptPer1m(BigDecimal.ONE.negate()))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> empty.setCompletionPer1m(BigDecimal.ONE.negate()))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  @DisplayName("真实迁移在 H2 可用，用量独立提交且关联 ID 仅随事件发布")
  void persistsIndependentlyOfOuterTransaction() {
    EmbeddedDatabase database = new EmbeddedDatabaseBuilder().generateUniqueName(true)
        .setType(EmbeddedDatabaseType.H2)
        .addScript("db/migration/V20261218.1__add_ai_usage_event.sql")
        .build();
    try {
      JdbcTemplate jdbc = new JdbcTemplate(database);
      var transactionManager = new JdbcTransactionManager(database);
      jdbc.execute("CREATE TABLE outer_work (id INTEGER PRIMARY KEY)");
      AiUsageRecorder recorder = recorder(jdbc, transactionManager);
      new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
        jdbc.update("INSERT INTO outer_work (id) VALUES (?)", 1);
        record(recorder, new DefaultUsage(4, 2));
        status.setRollbackOnly();
      });

      assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM outer_work", Integer.class)).isZero();
      assertThat(jdbc.queryForObject("SELECT total_tokens FROM ai_usage_event", Integer.class))
          .isEqualTo(6);
      assertThat(jdbc.queryForObject("SELECT trace_id FROM ai_usage_event", String.class))
          .isEqualTo("trace");
      assertThat(jdbc.queryForObject("""
          SELECT COUNT(*) FROM information_schema.columns
          WHERE table_name = 'AI_USAGE_EVENT' AND column_name = 'CORRELATION_ID'
          """, Integer.class)).isZero();
      assertThat(events).singleElement().extracting(AiUsageEvent::correlationId).isEqualTo("sample");
    } finally {
      database.shutdown();
    }
  }

  @Test
  @DisplayName("短事务提交失败后仍尝试事件和指标，监听器异常也被隔离")
  void attemptsEventAndMetricsEvenWhenPersistenceFails() {
    PlatformTransactionManager manager = mock(PlatformTransactionManager.class);
    ApplicationEventPublisher publisher = mock(ApplicationEventPublisher.class);
    when(manager.getTransaction(any(TransactionDefinition.class))).thenAnswer(invocation -> {
      TransactionDefinition definition = invocation.getArgument(0);
      assertThat(definition.getPropagationBehavior())
          .isEqualTo(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
      assertThat(definition.getTimeout()).isBetween(1, 5);
      return new SimpleTransactionStatus();
    });
    doThrow(new IllegalStateException("commit failed"))
        .when(manager).commit(any(SimpleTransactionStatus.class));
    doThrow(new IllegalStateException("listener failed")).when(publisher).publishEvent(any(Object.class));
    JdbcTemplate jdbc = mock(JdbcTemplate.class);
    AiUsageRecorder recorder =
        new AiUsageRecorder(jdbc, properties, beans.getBeanProvider(MeterRegistry.class), publisher, manager);

    assertThatCode(() -> record(recorder, new DefaultUsage(4, 2))).doesNotThrowAnyException();
    verify(manager).commit(any(SimpleTransactionStatus.class));
    verify(publisher).publishEvent(any(AiUsageEvent.class));
    assertThat(meters.get("app.ai.calls").counter().count()).isEqualTo(1.0);
  }

  @Test
  @DisplayName("用量 trace 优先沿用调用快照，否则在记账 span 开始前取当前 trace")
  void resolvesTraceBeforeRecordingStarts() {
    ObservationRegistry registry = ObservationRegistry.create();
    Tracer tracer = mock(Tracer.class);
    Span callSpan = mock(Span.class);
    TraceContext callTrace = mock(TraceContext.class);
    when(callSpan.context()).thenReturn(callTrace);
    when(callTrace.traceId()).thenReturn("caller-trace");
    AtomicBoolean recording = new AtomicBoolean();
    AtomicReference<Span> currentSpan = new AtomicReference<>(callSpan);
    when(tracer.currentSpan()).thenAnswer(invocation -> {
      assertThat(recording).isFalse();
      return currentSpan.get();
    });
    List<Observation.Context> recorded = new ArrayList<>();
    registry.observationConfig().observationHandler(new ObservationHandler<Observation.Context>() {
      @Override
      public boolean supportsContext(Observation.Context context) {
        return "ai.usage.record".equals(context.getName());
      }

      @Override
      public void onStart(Observation.Context context) {
        recording.set(true);
      }

      @Override
      public void onStop(Observation.Context context) {
        recorded.add(context);
        recording.set(false);
      }
    });
    AiUsageRecorder recorder = new AiUsageRecorder(null, properties,
        beans.getBeanProvider(MeterRegistry.class), event -> events.add((AiUsageEvent) event),
        null, registry, tracer);

    recorder.recordChat("p", "model", 1L, "individual user text", null, new DefaultUsage(4, 2),
        2, false, "private model response", "snapshot-trace", "sample");
    recorder.recordEmbedding("p", "model", 1L, null, new DefaultUsage(4, 2), 2, true, null,
        null, null);
    currentSpan.set(null);
    recorder.recordEmbedding("p", "model", 1L, null, new DefaultUsage(4, 2), 2, true, null,
        null, null);

    assertThat(events).extracting(AiUsageEvent::traceId)
        .containsExactly("snapshot-trace", "caller-trace", null);
    assertThat(events.getFirst().scene()).isEqualTo("individual user text");
    assertThat(events.getFirst().errorKind()).isEqualTo("private model response");
    assertThat(recorded).hasSize(3);
    assertThat(recorded.getFirst().getLowCardinalityKeyValue("scene").getValue()).isEqualTo("other");
    assertThat(recorded.getFirst().getLowCardinalityKeyValue("errorKind")).isNull();
    assertThat(registry.getCurrentObservation()).isNull();
  }

  private AiUsageRecorder recorder(JdbcTemplate jdbc, PlatformTransactionManager transactions) {
    return new AiUsageRecorder(jdbc, properties, beans.getBeanProvider(MeterRegistry.class),
        event -> events.add((AiUsageEvent) event), transactions);
  }

  private static void record(AiUsageRecorder recorder, Usage usage) {
    recorder.recordChat("p", "model", 1L, "chat", null, usage, 2, true, null, "trace", "sample");
  }

  private static AiUsageProperties.ModelPricing pricing(String prompt, String completion) {
    var pricing = new AiUsageProperties.ModelPricing();
    pricing.setPromptPer1m(new BigDecimal(prompt));
    pricing.setCompletionPer1m(completion == null ? null : new BigDecimal(completion));
    return pricing;
  }

  private static Usage usage(Integer prompt, Integer completion) {
    return new PartialUsage(prompt, completion);
  }

  private static class PartialUsage implements Usage {
    private final Integer prompt;
    private final Integer completion;

    PartialUsage(Integer prompt, Integer completion) {
      this.prompt = prompt;
      this.completion = completion;
    }

    @Override
    public Integer getPromptTokens() {
      return prompt;
    }

    @Override
    public Integer getCompletionTokens() {
      return completion;
    }

    @Override
    public Object getNativeUsage() {
      return null;
    }
  }
}

package interview.guide.rag;

import interview.guide.common.ai.usage.AiUsageEvent;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("评测样本用量采集器")
class RagEvalUsageCollectorTest {

  private static AiUsageEvent event(String correlationId, Integer prompt, Integer completion,
                                    Integer total, BigDecimal cost, boolean success) {
    return new AiUsageEvent(1L, "p", "model", "chat", prompt, completion, total, cost,
        success ? 10L : 5L, success, success ? null : "ERROR", "trace", null,
        Instant.parse("2026-01-01T00:00:00Z"), correlationId);
  }

  @Test
  @DisplayName("Spring 将发布的 record 事件交付给样本窗口")
  void receivesSpringPayloadEvent() {
    try (var context = new AnnotationConfigApplicationContext(RagEvalUsageCollector.class)) {
      RagEvalUsageCollector collector = context.getBean(RagEvalUsageCollector.class);
      try (var window = collector.open("spring-event")) {
        context.publishEvent(event("spring-event", 4, 2, 6, BigDecimal.ZERO, true));
        assertThat(window.snapshot()).containsEntry("calls", 1).containsEntry("totalTokens", 6L);
      }
    }
  }

  @Test
  @DisplayName("仅按 correlationId 归因，并发窗口互不串样本")
  void isolatesByCorrelationId() {
    RagEvalUsageCollector collector = new RagEvalUsageCollector();
    var first = collector.open("sample-1");
    var second = collector.open("sample-2");
    collector.onEvent(event("sample-2", 20, 5, 25, new BigDecimal("0.10"), true));
    collector.onEvent(event("sample-1", 100, 10, 110, new BigDecimal("0.50"), true));
    collector.onEvent(event("unknown", 999, 999, 1998, new BigDecimal("9.99"), true));
    collector.onEvent(event(null, 999, 999, 1998, new BigDecimal("9.99"), true));

    assertThat(first.snapshot()).containsEntry("calls", 1).containsEntry("totalTokens", 110L)
        .containsEntry("costCny", new BigDecimal("0.50"));
    assertThat(second.snapshot()).containsEntry("calls", 1).containsEntry("totalTokens", 25L)
        .containsEntry("costCny", new BigDecimal("0.10"));
  }

  @Test
  @DisplayName("窗口关闭后的迟到事件不会进入当前或后续样本")
  void lateEventDoesNotLeakToNextSample() {
    RagEvalUsageCollector collector = new RagEvalUsageCollector();
    var first = collector.open("sample-1");
    collector.onEvent(event("sample-1", 100, 10, 110, new BigDecimal("0.50"), true));
    first.close();
    var frozen = first.snapshot();
    var second = collector.open("sample-2");

    collector.onEvent(event("sample-1", 7, 7, 14, new BigDecimal("0.07"), true));
    collector.onEvent(event("sample-2", 30, 3, 33, new BigDecimal("0.03"), true));

    assertThat(first.snapshot()).isEqualTo(frozen).containsEntry("calls", 1);
    assertThat(second.snapshot()).containsEntry("calls", 1).containsEntry("totalTokens", 33L);
  }

  @Test
  @DisplayName("无事件时 token 与费用为 null 而非估算零")
  void noEventsMeansUnknown() {
    RagEvalUsageCollector collector = new RagEvalUsageCollector();
    var window = collector.open("empty");
    window.close();
    assertThat(window.snapshot()).containsEntry("calls", 0)
        .containsEntry("promptTokens", null).containsEntry("completionTokens", null)
        .containsEntry("totalTokens", null).containsEntry("costCny", null);
    assertThat(RagEvalUsageCollector.hasRecordedUsage(window.snapshot())).isFalse();
  }

  @Nested
  @DisplayName("缺失 token 与缺失价格")
  class MissingData {

    @Test
    @DisplayName("missing usage 保留 null 并累计 missingUsageCalls")
    void missingUsageKeepsNull() {
      RagEvalUsageCollector collector = new RagEvalUsageCollector();
      var window = collector.open("s1");
      collector.onEvent(event("s1", null, null, null, null, false));
      Map<String, Object> snapshot = window.snapshot();
      assertThat(snapshot).containsEntry("calls", 1).containsEntry("failedCalls", 1)
          .containsEntry("promptTokens", null).containsEntry("completionTokens", null)
          .containsEntry("totalTokens", null).containsEntry("costCny", null)
          .containsEntry("missingUsageCalls", 1).containsEntry("unpricedCalls", 0);
    }

    @Test
    @DisplayName("已知 token 但缺失价格时 token 保留、costCny 为 null，不估算费用")
    void missingPriceKeepsTokensNullCost() {
      RagEvalUsageCollector collector = new RagEvalUsageCollector();
      var window = collector.open("s1");
      collector.onEvent(event("s1", 100, 20, 120, null, true));
      Map<String, Object> snapshot = window.snapshot();
      assertThat(snapshot).containsEntry("promptTokens", 100L).containsEntry("completionTokens", 20L)
          .containsEntry("totalTokens", 120L).containsEntry("costCny", null)
          .containsEntry("missingUsageCalls", 0).containsEntry("unpricedCalls", 1);
    }

    @Test
    @DisplayName("仅有总 token 的调用同时计入缺失分项与费用覆盖")
    void totalOnlyUsageCountsAsUnpriced() {
      RagEvalUsageCollector collector = new RagEvalUsageCollector();
      try (var window = collector.open("total-only")) {
        collector.onEvent(event("total-only", null, null, 7, null, true));
        assertThat(window.snapshot()).containsEntry("promptTokens", null)
            .containsEntry("completionTokens", null).containsEntry("totalTokens", 7L)
            .containsEntry("costCny", null).containsEntry("missingUsageCalls", 1)
            .containsEntry("unpricedCalls", 1);
      }
    }

    @Test
    @DisplayName("真实零 token 保留为有效 0，缺失 token 分项使对应聚合为 null")
    void zeroIsValidButPartialNullPropagates() {
      RagEvalUsageCollector collector = new RagEvalUsageCollector();
      var zero = collector.open("zero");
      collector.onEvent(event("zero", 0, 0, 0, BigDecimal.ZERO, true));
      assertThat(zero.snapshot()).containsEntry("promptTokens", 0L)
          .containsEntry("completionTokens", 0L).containsEntry("totalTokens", 0L)
          .containsEntry("costCny", BigDecimal.ZERO);

      var partial = collector.open("partial");
      collector.onEvent(event("partial", 10, 5, 15, new BigDecimal("0.01"), true));
      collector.onEvent(event("partial", null, 5, 5, new BigDecimal("0.01"), true));
      assertThat(partial.snapshot()).containsEntry("promptTokens", null)
          .containsEntry("completionTokens", 10L).containsEntry("totalTokens", 20L)
          .containsEntry("costCny", null)
          .containsEntry("missingUsageCalls", 1);
    }
  }

  @Nested
  @DisplayName("覆盖计数")
  class Coverage {

    @Test
    @DisplayName("summary.usageRecordedSamples 只统计实际采集到调用的样本")
    void recordedSamplesCountsActualData() {
      RagEvalUsageCollector collector = new RagEvalUsageCollector();
      var a = collector.open("a");
      var b = collector.open("b");
      var c = collector.open("c");
      collector.onEvent(event("a", 10, 5, 15, new BigDecimal("0.01"), true));
      collector.onEvent(event("b", 20, 10, 30, null, false));
      c.close();
      List<Map<String, Object>> rows = List.of(
          Map.of("id", "a", "tokenUsage", a.snapshot()),
          Map.of("id", "b", "tokenUsage", b.snapshot()),
          Map.of("id", "c", "tokenUsage", c.snapshot()),
          Map.of("id", "legacy"),
          Map.of("id", "legacy-map", "tokenUsage", Map.of("promptTokens", 9)));
      Map<String, Object> summary = RagEvalUsageCollector.summarize(rows);
      assertThat(summary).containsEntry("samples", 5).containsEntry("recordedSamples", 2)
          .containsEntry("calls", 2L).containsEntry("failedCalls", 1L)
          .containsEntry("promptTokens", 30L).containsEntry("completionTokens", 15L)
          .containsEntry("totalTokens", 45L).containsEntry("costCny", null)
          .containsEntry("missingUsageCalls", 0L).containsEntry("unpricedCalls", 1L);
    }

    @Test
    @DisplayName("无任何样本采集数据时汇总计零且 token 与费用为 null")
    void noRecordedData() {
      Map<String, Object> summary = RagEvalUsageCollector.summarize(List.of(
          Map.of("id", "legacy"), Map.of("id", "empty", "tokenUsage", Map.of())));
      assertThat(summary).containsEntry("samples", 2).containsEntry("recordedSamples", 0)
          .containsEntry("promptTokens", null).containsEntry("totalTokens", null)
          .containsEntry("costCny", null);
      assertThat(new LinkedHashMap<>(summary)).containsEntry("calls", 0L);
    }
  }
}

package interview.guide.modules.interviewcoach.service;

import interview.guide.common.ai.usage.AiUsageEvent;
import java.math.BigDecimal;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import org.springframework.ai.chat.metadata.EmptyUsage;
import org.springframework.ai.chat.metadata.Usage;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

@Component
class CoachUsageCollector {

  private final ConcurrentMap<String, StepUsage> active = new ConcurrentHashMap<>();

  StepUsage open(Long runId) {
    StepUsage step = new StepUsage(runId);
    active.put(step.correlationId, step);
    return step;
  }

  @EventListener
  public void onUsage(AiUsageEvent event) {
    if (event.agentRunId() == null || event.correlationId() == null) {
      return;
    }
    StepUsage step = active.get(event.correlationId());
    if (step != null && Objects.equals(step.runId, event.agentRunId())) {
      step.add(UsageTotals.from(event));
    }
  }

  final class StepUsage implements AutoCloseable {

    private final String correlationId = UUID.randomUUID().toString();
    private final Long runId;
    private UsageTotals total = UsageTotals.NONE;
    private boolean closed;

    private StepUsage(Long runId) {
      this.runId = runId;
    }

    String correlationId() {
      return correlationId;
    }

    synchronized UsageTotals snapshot() {
      return total;
    }

    private synchronized void add(UsageTotals usage) {
      if (!closed) {
        total = total.plus(usage);
      }
    }

    @Override
    public synchronized void close() {
      closed = true;
      active.remove(correlationId, this);
    }
  }

  record UsageTotals(boolean hasCalls, Long prompt, Long completion, BigDecimal cost,
                     long knownTokens) {

    static final UsageTotals NONE = new UsageTotals(false, null, null, null, 0);
    static final UsageTotals UNKNOWN = new UsageTotals(true, null, null, null, 0);

    static UsageTotals from(AiUsageEvent event) {
      return of(event.promptTokens(), event.completionTokens(), event.totalTokens(), event.costCny());
    }

    static UsageTotals from(Usage usage) {
      if (usage == null || usage instanceof EmptyUsage) {
        return UNKNOWN;
      }
      return of(usage.getPromptTokens(), usage.getCompletionTokens(), usage.getTotalTokens(), null);
    }

    private static UsageTotals of(Integer prompt, Integer completion, Integer total, BigDecimal cost) {
      Long input = nonNegative(prompt);
      Long output = nonNegative(completion);
      Long knownTotal = nonNegative(total);
      long knownParts = (input == null ? 0 : input) + (output == null ? 0 : output);
      return new UsageTotals(true, input, output, cost,
          knownTotal == null ? knownParts : Math.max(knownTotal, knownParts));
    }

    UsageTotals plus(UsageTotals other) {
      if (!other.hasCalls) {
        return this;
      }
      if (!hasCalls) {
        return other;
      }
      return new UsageTotals(true,
          prompt == null || other.prompt == null ? null : prompt + other.prompt,
          completion == null || other.completion == null ? null : completion + other.completion,
          cost == null || other.cost == null ? null : cost.add(other.cost),
          knownTokens + other.knownTokens);
    }

    private static Long nonNegative(Integer value) {
      return value == null || value < 0 ? null : value.longValue();
    }
  }
}

package interview.guide.rag;

import interview.guide.common.ai.usage.AiUsageEvent;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.context.event.EventListener;

/** 评测样本用量采集器：严格按 AiUsageEvent.correlationId 归因，不做全局“当前样本”推断。 */
public final class RagEvalUsageCollector {
  private final ConcurrentHashMap<String, Window> windows = new ConcurrentHashMap<>();

  public Window open(String correlationId) {
    if (correlationId == null || correlationId.isBlank()) {
      throw new IllegalArgumentException("correlationId 不能为空");
    }
    Window window = new Window(correlationId);
    if (windows.putIfAbsent(correlationId, window) != null) {
      throw new IllegalStateException("correlationId 重复: " + correlationId);
    }
    return window;
  }

  @EventListener
  public void onEvent(AiUsageEvent event) {
    if (event == null || event.correlationId() == null) {
      return;
    }
    Window window = windows.get(event.correlationId());
    if (window != null) {
      window.record(event);
    }
  }

  public static boolean hasRecordedUsage(Object tokenUsage) {
    return tokenUsage instanceof Map<?, ?> map && map.get("calls") instanceof Number calls
        && calls.longValue() > 0;
  }

  /** 运行级汇总只依赖样本内实际采集的数据；任一已采集样本缺失的维度保持 null。 */
  public static Map<String, Object> summarize(List<Map<String, Object>> sampleResults) {
    int recorded = 0;
    long calls = 0;
    long failedCalls = 0;
    long missingUsage = 0;
    long unpriced = 0;
    long prompt = 0;
    long completion = 0;
    long total = 0;
    BigDecimal cost = BigDecimal.ZERO;
    boolean promptKnown = true;
    boolean completionKnown = true;
    boolean totalKnown = true;
    boolean costKnown = true;
    for (Map<String, Object> row : sampleResults) {
      Object value = row.get("tokenUsage");
      if (!hasRecordedUsage(value)) {
        continue;
      }
      recorded++;
      Map<?, ?> usage = (Map<?, ?>) value;
      calls += count(usage.get("calls"));
      failedCalls += count(usage.get("failedCalls"));
      missingUsage += count(usage.get("missingUsageCalls"));
      unpriced += count(usage.get("unpricedCalls"));
      if (usage.get("promptTokens") instanceof Number n) {
        prompt += n.longValue();
      } else {
        promptKnown = false;
      }
      if (usage.get("completionTokens") instanceof Number n) {
        completion += n.longValue();
      } else {
        completionKnown = false;
      }
      if (usage.get("totalTokens") instanceof Number n) {
        total += n.longValue();
      } else {
        totalKnown = false;
      }
      if (usage.get("costCny") instanceof BigDecimal amount) {
        cost = cost.add(amount);
      } else {
        costKnown = false;
      }
    }
    Map<String, Object> result = new LinkedHashMap<>();
    result.put("samples", sampleResults.size());
    result.put("recordedSamples", recorded);
    result.put("calls", calls);
    result.put("failedCalls", failedCalls);
    result.put("promptTokens", recorded > 0 && promptKnown ? prompt : null);
    result.put("completionTokens", recorded > 0 && completionKnown ? completion : null);
    result.put("totalTokens", recorded > 0 && totalKnown ? total : null);
    result.put("costCny", recorded > 0 && costKnown ? cost : null);
    result.put("missingUsageCalls", missingUsage);
    result.put("unpricedCalls", unpriced);
    return result;
  }

  private static long count(Object value) {
    return value instanceof Number n ? n.longValue() : 0L;
  }

  public final class Window implements AutoCloseable {
    private final String correlationId;
    private final List<AiUsageEvent> accepted = new ArrayList<>();
    private boolean open = true;

    private Window(String correlationId) {
      this.correlationId = correlationId;
    }

    private synchronized void record(AiUsageEvent event) {
      if (open) {
        accepted.add(event);
      }
    }

    public String correlationId() {
      return correlationId;
    }

    @Override
    public synchronized void close() {
      open = false;
      windows.remove(correlationId, this);
    }

    public synchronized Map<String, Object> snapshot() {
      int calls = accepted.size();
      int failed = 0;
      int missingUsage = 0;
      int unpriced = 0;
      long prompt = 0;
      long completion = 0;
      long total = 0;
      BigDecimal cost = BigDecimal.ZERO;
      boolean promptKnown = true;
      boolean completionKnown = true;
      boolean totalKnown = true;
      boolean costKnown = true;
      for (AiUsageEvent event : accepted) {
        if (!event.success()) {
          failed++;
        }
        if (event.promptTokens() == null || event.completionTokens() == null || event.totalTokens() == null) {
          missingUsage++;
          costKnown = false;
        }
        if (event.promptTokens() == null) {
          promptKnown = false;
        } else {
          prompt += event.promptTokens();
        }
        if (event.completionTokens() == null) {
          completionKnown = false;
        } else {
          completion += event.completionTokens();
        }
        if (event.totalTokens() == null) {
          totalKnown = false;
        } else {
          total += event.totalTokens();
        }
        if (event.costCny() == null) {
          if (event.promptTokens() != null || event.completionTokens() != null
              || event.totalTokens() != null) {
            unpriced++;
          }
          costKnown = false;
        } else {
          cost = cost.add(event.costCny());
        }
      }
      Map<String, Object> result = new LinkedHashMap<>();
      result.put("calls", calls);
      result.put("failedCalls", failed);
      result.put("promptTokens", calls > 0 && promptKnown ? prompt : null);
      result.put("completionTokens", calls > 0 && completionKnown ? completion : null);
      result.put("totalTokens", calls > 0 && totalKnown ? total : null);
      result.put("costCny", calls > 0 && costKnown ? cost : null);
      result.put("missingUsageCalls", missingUsage);
      result.put("unpricedCalls", unpriced);
      return Collections.unmodifiableMap(result);
    }
  }
}

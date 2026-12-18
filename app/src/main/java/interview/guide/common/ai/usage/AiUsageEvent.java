package interview.guide.common.ai.usage;

import java.math.BigDecimal;
import java.time.Instant;

/**
 * 一次 AI 调用的用量事件。correlationId 仅用于应用内事件归因。
 */
public record AiUsageEvent(
  Long userId,
  String providerId,
  String model,
  String scene,
  Integer promptTokens,
  Integer completionTokens,
  Integer totalTokens,
  BigDecimal costCny,
  long latencyMs,
  boolean success,
  String errorKind,
  String traceId,
  Long agentRunId,
  Instant createdAt,
  String correlationId) {

  public AiUsageEvent(
    Long userId,
    String providerId,
    String model,
    String scene,
    Integer promptTokens,
    Integer completionTokens,
    Integer totalTokens,
    BigDecimal costCny,
    long latencyMs,
    boolean success,
    String errorKind,
    String traceId,
    Long agentRunId,
    Instant createdAt
  ) {
    this(userId, providerId, model, scene, promptTokens, completionTokens, totalTokens,
      costCny, latencyMs, success, errorKind, traceId, agentRunId, createdAt, null);
  }
}

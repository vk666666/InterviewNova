package interview.guide.common.ai.usage;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import interview.guide.common.observability.AiObservations;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import org.springframework.ai.chat.metadata.EmptyUsage;
import org.springframework.ai.chat.metadata.Usage;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * AI 用量落库、计价、指标与事件发布。
 *
 * <p>所有异常都在内部消化（只记日志与指标），绝不影响业务主链路。
 */
@Slf4j
@Component
public class AiUsageRecorder {

  private static final String METRIC_CALLS = "app.ai.calls";
  private static final String METRIC_TOKENS = "app.ai.tokens";
  private static final String METRIC_COST = "app.ai.cost.cny";
  private static final String METRIC_MISSING_USAGE = "app.ai.usage.missing";
  private static final String METRIC_PRICING_MISSING = "app.ai.usage.pricing_missing";
  private static final String METRIC_LATENCY = "app.ai.latency";
  private static final BigDecimal ONE_MILLION = BigDecimal.valueOf(1_000_000);
  private static final int COST_SCALE = 6;
  private static final int MAX_TRACE_LENGTH = 32;
  private static final int MAX_ERROR_KIND_LENGTH = 64;
  private static final int PERSIST_TIMEOUT_SECONDS = 2;

  private record PreparedUsage(
    Integer promptTokens,
    Integer completionTokens,
    Integer totalTokens,
    BigDecimal costCny
  ) {
  }

  private final JdbcTemplate jdbcTemplate;
  private final AiUsageProperties properties;
  private final MeterRegistry meterRegistry;
  private final ApplicationEventPublisher eventPublisher;
  private final TransactionTemplate persistTransaction;
  private final ObservationRegistry observationRegistry;
  private final Tracer tracer;

  @Autowired
  public AiUsageRecorder(
    JdbcTemplate jdbcTemplate,
    AiUsageProperties properties,
    ObjectProvider<MeterRegistry> meterRegistryProvider,
    ApplicationEventPublisher eventPublisher,
    PlatformTransactionManager transactionManager,
    ObjectProvider<ObservationRegistry> observationRegistry,
    ObjectProvider<Tracer> tracer
  ) {
    this(jdbcTemplate, properties, meterRegistryProvider, eventPublisher, transactionManager,
      observationRegistry.getIfAvailable(() -> ObservationRegistry.NOOP), tracer.getIfAvailable());
  }

  AiUsageRecorder(
    JdbcTemplate jdbcTemplate,
    AiUsageProperties properties,
    ObjectProvider<MeterRegistry> meterRegistryProvider,
    ApplicationEventPublisher eventPublisher,
    PlatformTransactionManager transactionManager,
    ObservationRegistry observationRegistry,
    Tracer tracer
  ) {
    this.jdbcTemplate = jdbcTemplate;
    this.properties = properties;
    this.meterRegistry = meterRegistryProvider == null ? null : meterRegistryProvider.getIfAvailable();
    this.eventPublisher = eventPublisher;
    this.persistTransaction = createTransactionTemplate(transactionManager);
    this.observationRegistry = observationRegistry;
    this.tracer = tracer;
  }

  public AiUsageRecorder(
    JdbcTemplate jdbcTemplate,
    AiUsageProperties properties,
    ObjectProvider<MeterRegistry> meterRegistryProvider,
    ApplicationEventPublisher eventPublisher,
    PlatformTransactionManager transactionManager
  ) {
    this(jdbcTemplate, properties, meterRegistryProvider, eventPublisher, transactionManager,
      ObservationRegistry.NOOP, null);
  }

  public AiUsageRecorder(
    JdbcTemplate jdbcTemplate,
    AiUsageProperties properties,
    ObjectProvider<MeterRegistry> meterRegistryProvider,
    ApplicationEventPublisher eventPublisher
  ) {
    this(jdbcTemplate, properties, meterRegistryProvider, eventPublisher,
        jdbcTemplate == null || jdbcTemplate.getDataSource() == null
            ? null : new JdbcTransactionManager(jdbcTemplate.getDataSource()));
  }

  private static TransactionTemplate createTransactionTemplate(PlatformTransactionManager manager) {
    if (manager == null) {
      return null;
    }
    TransactionTemplate template = new TransactionTemplate(manager);
    template.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    template.setTimeout(PERSIST_TIMEOUT_SECONDS);
    return template;
  }

  public boolean enabled() {
    return properties.isEnabled();
  }

  public void recordChat(
    String providerId,
    String model,
    Long userId,
    String scene,
    Long agentRunId,
    Usage usage,
    long latencyMs,
    boolean success,
    String errorKind
  ) {
    recordChat(providerId, model, userId, scene, agentRunId, usage, latencyMs, success,
        errorKind, AiCallContext.snapshot().traceId(), AiCallContext.correlationId());
  }

  public void recordChat(
    String providerId,
    String model,
    Long userId,
    String scene,
    Long agentRunId,
    Usage usage,
    long latencyMs,
    boolean success,
    String errorKind,
    String traceId,
    String correlationId
  ) {
    record(providerId, model, userId, scene, agentRunId, usage, latencyMs, success,
      errorKind, traceId, correlationId);
  }

  public void recordEmbedding(
    String providerId,
    String model,
    Long userId,
    Long agentRunId,
    Usage usage,
    long latencyMs,
    boolean success,
    String errorKind
  ) {
    recordEmbedding(providerId, model, userId, agentRunId, usage, latencyMs, success,
        errorKind, AiCallContext.snapshot().traceId(), AiCallContext.correlationId());
  }

  public void recordEmbedding(
    String providerId,
    String model,
    Long userId,
    Long agentRunId,
    Usage usage,
    long latencyMs,
    boolean success,
    String errorKind,
    String traceId,
    String correlationId
  ) {
    record(providerId, model, userId, "embedding", agentRunId, usage, latencyMs, success,
      errorKind, traceId, correlationId);
  }

  private void record(
    String providerId,
    String model,
    Long userId,
    String scene,
    Long agentRunId,
    Usage usage,
    long latencyMs,
    boolean success,
    String errorKind,
    String traceId,
    String correlationId
  ) {
    if (!properties.isEnabled()) {
      return;
    }
    // 先确定调用归因，记账 span 自己生成的 trace 不会写入事件。
    String safeTrace = resolveTraceId(traceId);
    String safeCorrelation = correlationId == null || correlationId.isBlank()
      ? null : correlationId;
    String safeScene = truncate(
      scene == null || scene.isBlank() ? AiCallContext.DEFAULT_SCENE : scene, 64);
    String safeErrorKind = errorKind == null ? null : truncate(errorKind, MAX_ERROR_KIND_LENGTH);
    Observation observation = Observation.createNotStarted("ai.usage.record", observationRegistry)
      .lowCardinalityKeyValue("scene", observationScene(safeScene))
      .lowCardinalityKeyValue("success", Boolean.toString(success));
    try (Observation.Scope ignored = observation.start().openScope()) {
      PreparedUsage prepared;
      try {
        prepared = extractUsage(model, usage);
      } catch (RuntimeException e) {
        AiObservations.recordError(observation, e);
        log.warn("读取 AI 用量失败: provider={}, model={}", providerId, model, e);
        prepared = new PreparedUsage(null, null, null, null);
      }
      AiUsageEvent event = new AiUsageEvent(
        userId, providerId, model, safeScene,
        prepared.promptTokens(), prepared.completionTokens(), prepared.totalTokens(),
        prepared.costCny(), latencyMs, success, safeErrorKind, safeTrace, agentRunId,
        Instant.now(), safeCorrelation);
      publishUsage(event, observation);
    } finally {
      observation.stop();
    }
  }

  private String resolveTraceId(String capturedTraceId) {
    if (capturedTraceId != null && !capturedTraceId.isBlank()) {
      return truncate(capturedTraceId, MAX_TRACE_LENGTH);
    }
    Span current = tracer == null ? null : tracer.currentSpan();
    if (current != null) {
      return truncate(current.context().traceId(), MAX_TRACE_LENGTH);
    }
    return null;
  }

  private static String observationScene(String scene) {
    return switch (scene) {
      case "chat", "embedding", "generate", "rewrite", "rerank", "agent", "voice" -> scene;
      case "structured_jd", "structured_unknown" -> "structured";
      default -> "other";
    };
  }

  private void publishUsage(AiUsageEvent event, Observation observation) {
    try {
      persist(event);
    } catch (RuntimeException e) {
      AiObservations.recordError(observation, e);
      log.warn("AI 用量落库失败，继续发布事件与指标: provider={}, model={}",
        event.providerId(), event.model(), e);
    }
    try {
      if (eventPublisher != null) {
        eventPublisher.publishEvent(event);
      }
    } catch (RuntimeException e) {
      AiObservations.recordError(observation, e);
      log.warn("发布 AI 用量事件失败: provider={}, model={}",
        event.providerId(), event.model(), e);
    }
    try {
      recordMetrics(event);
    } catch (RuntimeException e) {
      AiObservations.recordError(observation, e);
      log.warn("记录 AI 用量指标失败: provider={}, model={}",
        event.providerId(), event.model(), e);
    }
  }

  private PreparedUsage extractUsage(String model, Usage usage) {
    if (usage == null || usage instanceof EmptyUsage) {
      return new PreparedUsage(null, null, null, null);
    }
    Integer promptTokens = nonNegative(usage.getPromptTokens());
    Integer completionTokens = nonNegative(usage.getCompletionTokens());
    Integer totalTokens = resolveTotalTokens(usage, promptTokens, completionTokens);
    BigDecimal costCny = estimateCost(model, promptTokens, completionTokens);
    return new PreparedUsage(promptTokens, completionTokens, totalTokens, costCny);
  }

  static String captureTraceId() {
    String value = MDC.get("traceId");
    if (value == null || value.isBlank()) {
      return null;
    }
    return truncate(value, MAX_TRACE_LENGTH);
  }

  private void persist(AiUsageEvent event) {
    if (jdbcTemplate == null) {
      return;
    }
    if (persistTransaction == null) {
      throw new IllegalStateException("AI usage persistence requires a transaction manager");
    }
    persistTransaction.executeWithoutResult(status -> insert(event));
  }

  private void insert(AiUsageEvent event) {
    jdbcTemplate.update(
      "INSERT INTO ai_usage_event (user_id, provider_id, model, scene, prompt_tokens, "
        + "completion_tokens, total_tokens, cost_cny, latency_ms, success, error_kind, "
        + "trace_id, agent_run_id, created_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
      event.userId(),
      event.providerId(),
      event.model(),
      event.scene(),
      event.promptTokens(),
      event.completionTokens(),
      event.totalTokens(),
      event.costCny(),
      (int) Math.min(Integer.MAX_VALUE, Math.max(0L, event.latencyMs())),
      event.success(),
      event.errorKind(),
      event.traceId(),
      event.agentRunId(),
      Timestamp.from(event.createdAt()));
  }

  private void recordMetrics(AiUsageEvent event) {
    if (meterRegistry == null) {
      return;
    }
    String provider = nullToUnknown(event.providerId());
    String model = nullToUnknown(event.model());
    String scene = nullToUnknown(event.scene());
    meterRegistry.counter(METRIC_CALLS,
      "provider", provider, "model", model, "scene", scene,
      "result", event.success() ? "success" : "failure").increment();
    if (event.promptTokens() != null) {
      meterRegistry.counter(METRIC_TOKENS, "provider", provider, "model", model, "type", "prompt")
        .increment(event.promptTokens());
    }
    if (event.completionTokens() != null) {
      meterRegistry.counter(METRIC_TOKENS, "provider", provider, "model", model, "type", "completion")
        .increment(event.completionTokens());
    }
    if (event.costCny() != null) {
      meterRegistry.counter(METRIC_COST, "provider", provider, "model", model)
        .increment(event.costCny().doubleValue());
    } else if (event.promptTokens() != null && event.completionTokens() != null) {
      meterRegistry.counter(METRIC_PRICING_MISSING, "model", model).increment();
    }
    if (event.promptTokens() == null || event.completionTokens() == null
        || event.totalTokens() == null) {
      meterRegistry.counter(METRIC_MISSING_USAGE, "provider", provider, "model", model).increment();
    }
    Timer.builder(METRIC_LATENCY)
      .tag("provider", provider)
      .tag("model", model)
      .tag("scene", scene)
      .publishPercentileHistogram()
      .register(meterRegistry)
      .record(Duration.ofNanos(TimeUnit.MILLISECONDS.toNanos(Math.max(0L, event.latencyMs()))));
  }

  /**
   * 按模型名精确匹配，其次按最长前缀匹配；未知模型返回 null（不虚构价格）。
   */
  Optional<AiUsageProperties.ModelPricing> pricingFor(String model) {
    Map<String, AiUsageProperties.ModelPricing> pricing = properties.getPricing();
    if (model == null || model.isBlank() || pricing == null || pricing.isEmpty()) {
      return Optional.empty();
    }
    AiUsageProperties.ModelPricing exact = pricing.get(model);
    if (exact != null) {
      return Optional.of(exact);
    }
    String bestKey = null;
    for (Map.Entry<String, AiUsageProperties.ModelPricing> entry : pricing.entrySet()) {
      String key = entry.getKey();
      if (entry.getValue() != null && key != null && !key.isBlank() && model.startsWith(key)
        && (bestKey == null || key.length() > bestKey.length())) {
        bestKey = key;
      }
    }
    return Optional.ofNullable(bestKey == null ? null : pricing.get(bestKey));
  }

  BigDecimal estimateCost(String model, Integer promptTokens, Integer completionTokens) {
    if (promptTokens == null || completionTokens == null) {
      return null;
    }
    Optional<AiUsageProperties.ModelPricing> pricing = pricingFor(model);
    if (pricing.isEmpty()) {
      return null;
    }
    AiUsageProperties.ModelPricing value = pricing.get();
    if (value.getPromptPer1m() == null || value.getCompletionPer1m() == null) {
      return null;
    }
    BigDecimal promptCost = value.getPromptPer1m().multiply(BigDecimal.valueOf(promptTokens));
    BigDecimal completionCost = value.getCompletionPer1m()
      .multiply(BigDecimal.valueOf(completionTokens));
    return promptCost.add(completionCost).divide(ONE_MILLION, COST_SCALE, RoundingMode.HALF_UP);
  }

  static boolean hasUsage(Usage usage) {
    return usage != null && !(usage instanceof EmptyUsage)
        && (nonNegative(usage.getPromptTokens()) != null
            || nonNegative(usage.getCompletionTokens()) != null
            || explicitTotal(usage) != null);
  }

  private static Integer resolveTotalTokens(Usage usage, Integer prompt, Integer completion) {
    Integer total = explicitTotal(usage);
    if (total != null) {
      return total;
    }
    if (prompt == null || completion == null || prompt > Integer.MAX_VALUE - completion) {
      return null;
    }
    return prompt + completion;
  }

  private static Integer explicitTotal(Usage usage) {
    try {
      // Usage 的默认实现会把未知的分项当作 0。
      if (usage.getClass().getMethod("getTotalTokens").getDeclaringClass() != Usage.class) {
        return nonNegative(usage.getTotalTokens());
      }
    } catch (NoSuchMethodException | RuntimeException error) {
      log.debug("读取 Usage.totalTokens 失败: type={}", usage.getClass().getName(), error);
    }
    return null;
  }

  private static Integer nonNegative(Integer tokens) {
    return tokens != null && tokens >= 0 ? tokens : null;
  }

  private static String nullToUnknown(String value) {
    return value == null || value.isBlank() ? "unknown" : value;
  }

  private static String truncate(String value, int maxLength) {
    if (value == null) {
      return null;
    }
    return value.length() <= maxLength ? value : value.substring(0, maxLength);
  }
}

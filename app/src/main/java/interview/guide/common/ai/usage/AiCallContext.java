package interview.guide.common.ai.usage;

/**
 * 当前线程的 AI 调用归因及供异步调用传递的快照。
 */
public final class AiCallContext {

  public static final String DEFAULT_SCENE = "chat";
  public static final String REACTOR_CONTEXT_KEY = AiCallContext.class.getName();

  public record Snapshot(
      Long userId, String scene, Long agentRunId, String correlationId, String traceId) {

    public Snapshot(Long userId, String scene, Long agentRunId) {
      this(userId, scene, agentRunId, null);
    }

    public Snapshot(Long userId, String scene, Long agentRunId, String correlationId) {
      this(userId, scene, agentRunId, correlationId, null);
    }
  }

  private static final ThreadLocal<Context> HOLDER = new ThreadLocal<>();

  private AiCallContext() {
  }

  private static final class Context {
    private Long userId;
    private Long agentRunId;
    private String scene = DEFAULT_SCENE;
    private String correlationId;
    private boolean traceCaptured;
    private String traceId;
  }

  private static Context context() {
    Context current = HOLDER.get();
    if (current == null) {
      current = new Context();
      HOLDER.set(current);
    }
    return current;
  }

  public static void setUserId(Long userId) {
    context().userId = userId;
  }

  public static Long userId() {
    Context current = HOLDER.get();
    return current == null ? null : current.userId;
  }

  public static Long agentRunId() {
    Context current = HOLDER.get();
    return current == null ? null : current.agentRunId;
  }

  public static String scene() {
    Context current = HOLDER.get();
    return current == null ? DEFAULT_SCENE : current.scene;
  }

  public static String correlationId() {
    Context current = HOLDER.get();
    return current == null ? null : current.correlationId;
  }

  public static Snapshot snapshot() {
    Context current = HOLDER.get();
    if (current == null) {
      return new Snapshot(null, DEFAULT_SCENE, null, null, AiUsageRecorder.captureTraceId());
    }
    return new Snapshot(current.userId, current.scene, current.agentRunId, current.correlationId,
        current.traceCaptured ? current.traceId : AiUsageRecorder.captureTraceId());
  }

  public static void clear() {
    HOLDER.remove();
  }

  public static Scope withScene(String scene) {
    Context current = context();
    String previous = current.scene;
    current.scene = scene == null || scene.isBlank() ? DEFAULT_SCENE : scene;
    return new Scope(() -> current.scene = previous);
  }

  public static Scope withAgentRun(Long runId) {
    Context current = context();
    Long previous = current.agentRunId;
    current.agentRunId = runId;
    return new Scope(() -> current.agentRunId = previous);
  }

  public static Scope withCorrelationId(String correlationId) {
    Context current = context();
    String previous = current.correlationId;
    current.correlationId = blankToNull(correlationId);
    return new Scope(() -> current.correlationId = previous);
  }

  public static Scope withSnapshot(Snapshot snapshot) {
    Context previous = HOLDER.get();
    Context current = new Context();
    if (snapshot != null) {
      current.userId = snapshot.userId();
      current.agentRunId = snapshot.agentRunId();
      String scene = blankToNull(snapshot.scene());
      current.scene = scene == null ? DEFAULT_SCENE : scene;
      current.correlationId = blankToNull(snapshot.correlationId());
    }
    current.traceCaptured = true;
    current.traceId = snapshot == null ? null : snapshot.traceId();
    HOLDER.set(current);
    return new Scope(() -> {
      if (previous == null) {
        HOLDER.remove();
      } else {
        HOLDER.set(previous);
      }
    });
  }

  private static String blankToNull(String value) {
    return value == null || value.isBlank() ? null : value;
  }

  public static final class Scope implements AutoCloseable {
    private final Runnable onClose;
    private boolean closed;

    private Scope(Runnable onClose) {
      this.onClose = onClose;
    }

    @Override
    public void close() {
      if (!closed) {
        closed = true;
        onClose.run();
      }
    }
  }
}

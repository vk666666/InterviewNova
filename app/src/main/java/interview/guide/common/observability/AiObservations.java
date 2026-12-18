package interview.guide.common.observability;

import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import io.micrometer.observation.contextpropagation.ObservationThreadLocalAccessor;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.function.Supplier;
import reactor.core.publisher.Flux;

public final class AiObservations {

  private AiObservations() {
  }

  public static <T> T observe(ObservationRegistry registry, String name,
      Map<String, String> low, Map<String, String> high, Supplier<T> task) {
    Observation observation = create(registry, name, low);
    high.forEach(observation::highCardinalityKeyValue);
    observation.start();
    try (Observation.Scope ignored = observation.openScope()) {
      return task.get();
    } catch (RuntimeException | Error failure) {
      recordError(observation, failure);
      throw failure;
    } finally {
      observation.stop();
    }
  }

  public static <T> Flux<T> observeFlux(ObservationRegistry registry, String name,
      Map<String, String> low, Supplier<Flux<T>> source) {
    return Flux.deferContextual(context -> {
      Observation observation = create(registry, name, low);
      if (observation.isNoop()) {
        return source.get();
      }
      if (context.hasKey(ObservationThreadLocalAccessor.KEY)) {
        observation.parentObservation(context.get(ObservationThreadLocalAccessor.KEY));
      }
      return Flux.using(observation::start,
          active -> Flux.defer(() -> active.scoped(source))
              .doOnError(failure -> recordError(active, failure))
              .contextWrite(contextWithParent ->
                  contextWithParent.put(ObservationThreadLocalAccessor.KEY, active)),
          Observation::stop, true);
    });
  }

  public static <T> Callable<T> propagate(ObservationRegistry registry, Callable<T> task) {
    Observation parent = registry == null ? null : registry.getCurrentObservation();
    if (parent == null || parent.isNoop()) {
      return task;
    }
    return () -> {
      try (Observation.Scope ignored = parent.openScope()) {
        return task.call();
      }
    };
  }

  public static void recordError(Observation observation, Throwable failure) {
    if (!observation.isNoop()) {
      // 观测处理器可能导出异常消息、cause 和堆栈，只传入原异常的类型。
      observation.error(new ObservationFailure(failure.getClass().getName()));
    }
  }

  private static Observation create(ObservationRegistry registry, String name,
      Map<String, String> low) {
    Observation observation = Observation.createNotStarted(
        name, registry == null ? ObservationRegistry.NOOP : registry);
    low.forEach(observation::lowCardinalityKeyValue);
    return observation;
  }

  private static final class ObservationFailure extends RuntimeException {

    private ObservationFailure(String errorType) {
      super(errorType, null, false, false);
    }
  }
}

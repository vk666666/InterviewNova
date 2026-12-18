package interview.guide.common.observability;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationHandler;
import io.micrometer.observation.ObservationRegistry;
import io.micrometer.observation.contextpropagation.ObservationThreadLocalAccessor;
import interview.guide.common.exception.BusinessException;
import interview.guide.common.exception.ErrorCode;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import reactor.test.StepVerifier;

class AiObservationsTest {

  private static final Duration TIMEOUT = Duration.ofSeconds(5);
  private final ObservationRegistry registry = ObservationRegistry.create();
  private final List<Observation.Context> stopped = new CopyOnWriteArrayList<>();

  AiObservationsTest() {
    registry.observationConfig().observationHandler(new ObservationHandler<Observation.Context>() {
      @Override
      public boolean supportsContext(Observation.Context context) {
        return true;
      }

      @Override
      public void onStop(Observation.Context context) {
        stopped.add(context);
      }
    });
  }

  @Test
  @DisplayName("同步调用保留业务异常对象，观测只记录异常类型并恢复父作用域")
  void preservesExceptionAndParentScope() {
    var failure = new BusinessException(ErrorCode.AI_SERVICE_ERROR, "private prompt and answer");
    Observation parent = Observation.start("request", registry);
    try (Observation.Scope ignored = parent.openScope()) {
      Throwable thrown = catchThrowable(() -> AiObservations.observe(registry, "operation",
          Map.of("mode", "single"), Map.of("sessionId", "id"), () -> { throw failure; }));
      assertThat(thrown).isSameAs(failure);
      assertThat(registry.getCurrentObservation()).isSameAs(parent);
    } finally {
      parent.stop();
    }

    Observation.Context operation = stopped.getFirst();
    assertThat(operation.getParentObservation()).isSameAs(parent);
    assertThat(operation.getLowCardinalityKeyValue("mode").getValue()).isEqualTo("single");
    assertThat(operation.getHighCardinalityKeyValue("sessionId").getValue()).isEqualTo("id");
    assertSanitized(operation, failure);
    assertThat(registry.getCurrentObservation()).isNull();
  }

  @Test
  @DisplayName("提交线程的父观测在执行线程生效，异常结束后复用线程没有残留")
  void propagatesToWorkerAndRestoresItOnFailure() throws Exception {
    var failure = new IllegalArgumentException("private model reply");
    var worker = new ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS,
        new LinkedBlockingQueue<>());
    Observation parent = Observation.start("agent.step", registry);
    try {
      Callable<String> task;
      try (Observation.Scope ignored = parent.openScope()) {
        task = AiObservations.propagate(registry, () -> {
          assertThat(registry.getCurrentObservation()).isSameAs(parent);
          return AiObservations.observe(registry, "model", Map.of(), Map.of(), () -> {
            throw failure;
          });
        });
      }

      assertThat(catchThrowable(() -> worker.submit(task).get(5, TimeUnit.SECONDS)))
          .hasCause(failure);
      assertThat(worker.submit(registry::getCurrentObservation).get(5, TimeUnit.SECONDS)).isNull();
      assertThat(stopped).singleElement().satisfies(context -> {
        assertThat(context.getParentObservation()).isSameAs(parent);
        assertSanitized(context, failure);
      });
    } finally {
      worker.shutdownNow();
      parent.stop();
    }
  }

  @Test
  @DisplayName("同一个 Flux 每次订阅独立，完成、异常和取消各停止一次")
  void observesEverySubscriptionThroughItsTerminalSignal() {
    var failure = new IllegalStateException("private HTTP response");
    var scheduler = Schedulers.newSingle("observation-worker");
    Observation parent = Observation.start("request", registry);
    try {
      Flux<String> stream = AiObservations.observeFlux(registry, "rag.generate", Map.of(),
          () -> {
            Observation inFactory = registry.getCurrentObservation();
            return Flux.deferContextual(context -> {
              Observation active = context.get(ObservationThreadLocalAccessor.KEY);
              assertThat(active).isSameAs(inFactory);
              assertThat(active.getContext().getParentObservation()).isSameAs(parent);
              Flux<String> source = switch (context.<String>get("signal")) {
                case "error" -> Flux.error(failure);
                case "cancel" -> Flux.concat(Flux.just("first"), Flux.never());
                default -> Flux.just("first");
              };
              return source.publishOn(scheduler);
            });
          });
      assertThat(stopped).isEmpty();

      StepVerifier.create(stream.contextWrite(context -> context
              .put(ObservationThreadLocalAccessor.KEY, parent).put("signal", "complete")))
          .expectNext("first").expectComplete().verify(TIMEOUT);
      StepVerifier.create(stream.contextWrite(context -> context
              .put(ObservationThreadLocalAccessor.KEY, parent).put("signal", "error")))
          .expectErrorSatisfies(error -> assertThat(error).isSameAs(failure)).verify(TIMEOUT);
      StepVerifier.create(stream.contextWrite(context -> context
              .put(ObservationThreadLocalAccessor.KEY, parent).put("signal", "cancel")))
          .expectNext("first").thenCancel().verify(TIMEOUT);

      assertThat(stopped).hasSize(3).doesNotHaveDuplicates();
      assertThat(stopped.get(0).getError()).isNull();
      assertSanitized(stopped.get(1), failure);
      assertThat(stopped.get(2).getError()).isNull();
      assertThat(registry.getCurrentObservation()).isNull();
      assertThat(Mono.fromCallable(() -> registry.getCurrentObservation() == null)
          .subscribeOn(scheduler).block(TIMEOUT)).isTrue();
    } finally {
      parent.stop();
      scheduler.dispose();
    }
  }

  @Test
  @DisplayName("空 registry 保留同步、流式和线程任务行为")
  void worksWithoutRegistry() throws Exception {
    assertThat(AiObservations.observe(null, "operation", Map.of(), Map.of(), () -> "value"))
        .isEqualTo("value");
    StepVerifier.create(AiObservations.observeFlux(null, "stream", Map.of(), () -> Flux.just(1)))
        .expectNext(1).expectComplete().verify(TIMEOUT);
    assertThat(AiObservations.propagate(null, () -> "value").call()).isEqualTo("value");
  }

  private static void assertSanitized(Observation.Context context, Throwable original) {
    assertThat(context.getError()).isNotSameAs(original)
        .hasMessage(original.getClass().getName()).hasNoCause();
    assertThat(context.getError().getStackTrace()).isEmpty();
  }
}

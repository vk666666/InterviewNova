package interview.guide.common.async;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationHandler;
import io.micrometer.observation.ObservationRegistry;
import io.micrometer.tracing.handler.DefaultTracingObservationHandler;
import io.micrometer.tracing.otel.bridge.OtelCurrentTraceContext;
import io.micrometer.tracing.otel.bridge.OtelTracer;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import interview.guide.common.constant.AsyncTaskStreamConstants;
import interview.guide.infrastructure.redis.RedisService;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.redisson.api.stream.StreamMessageId;
import org.slf4j.MDC;

class AbstractStreamConsumerTest {

  @Test
  @DisplayName("同批 Redis 消息各用独立根 trace，作用域关闭后复用线程没有残留")
  void isolatesEachMessageOnTheConsumerThread() throws Exception {
    ObservationRegistry registry = ObservationRegistry.create();
    List<Observation.Context> stopped = new ArrayList<>();
    RedisService redis = mock(RedisService.class);
    TestConsumer consumer = new TestConsumer(redis);
    consumer.setObservationRegistry(registry);
    var first = new StreamMessageId(1, 0);
    var second = new StreamMessageId(2, 0);
    var completed = new CompletableFuture<String>();

    try (var sdk = SdkTracerProvider.builder().build()) {
      var tracer = new OtelTracer(sdk.get("test"), new OtelCurrentTraceContext(), event -> {});
      registry.observationConfig().observationHandler(new DefaultTracingObservationHandler(tracer));
      registry.observationConfig().observationHandler(new ObservationHandler<Observation.Context>() {
        @Override
        public boolean supportsContext(Observation.Context context) {
          return "stream.consume".equals(context.getName());
        }

        @Override
        public void onStop(Observation.Context context) {
          stopped.add(context);
        }
      });

      when(redis.streamConsumeMessages(anyString(), anyString(), anyString(), anyInt(), anyLong(),
          anyLong(), anyInt(), any(RedisService.StreamMessageProcessor.class))).thenAnswer(call -> {
            RedisService.StreamMessageProcessor process = call.getArgument(7);
            try {
              Observation outer = Observation.start("poll", registry);
              String outerTrace;
              try (Observation.Scope ignored = outer.openScope()) {
                outerTrace = Span.current().getSpanContext().getTraceId();
                String outerSpan = Span.current().getSpanContext().getSpanId();
                MDC.put("traceId", outerTrace);
                MDC.put("spanId", outerSpan);
                process.process(first, Map.of("resumeId", "41", "sessionId", "abcdef0123456789",
                    "traceparent", "00-" + outerTrace + "-" + outerSpan + "-01"));
                assertThat(registry.getCurrentObservation()).isSameAs(outer);
                assertThat(Span.current().getSpanContext().getTraceId()).isEqualTo(outerTrace);
                assertThat(MDC.get("traceId")).isEqualTo(outerTrace);
                assertThat(MDC.get("spanId")).isEqualTo(outerSpan);
              } finally {
                outer.stop();
                MDC.remove("traceId");
                MDC.remove("spanId");
              }
              process.process(second, Map.of("resumeId", "42", "retryCount", "1"));
              assertThat(registry.getCurrentObservation()).isNull();
              assertThat(Span.current().getSpanContext().isValid()).isFalse();
              assertThat(MDC.get("traceId")).isNull();
              assertThat(MDC.get("spanId")).isNull();
              completed.complete(outerTrace);
            } catch (Throwable failure) {
              completed.completeExceptionally(failure);
            } finally {
              consumer.shutdown();
            }
            return true;
          });

      consumer.init();
      String outerTrace = completed.get(5, TimeUnit.SECONDS);
      assertThat(consumer.traceIds).hasSize(2).doesNotHaveDuplicates().doesNotContain(outerTrace);
      assertThat(stopped).hasSize(2).allSatisfy(span -> {
        assertThat(span.getParentObservation()).isNull();
        assertThat(span.getLowCardinalityKeyValue("sessionId")).isNull();
        assertThat(span.getLowCardinalityKeyValue("resumeId")).isNull();
        assertThat(span.getHighCardinalityKeyValue("traceparent")).isNull();
      });
      assertThat(stopped.get(0).getHighCardinalityKeyValue("sessionId").getValue())
          .isEqualTo("abcdef0123456789");
      assertThat(stopped.get(0).getHighCardinalityKeyValue("resumeId").getValue()).isEqualTo("41");
      assertThat(stopped.get(0).getError()).hasMessage(IllegalStateException.class.getName());
      assertThat(stopped.get(1).getLowCardinalityKeyValue("retryCount").getValue()).isEqualTo("1");
      assertThat(stopped.get(1).getError()).isNull();
      assertThat(consumer.retries).containsExactly(1);
      verify(redis).streamAck(consumer.streamKey(), consumer.groupName(), first);
      verify(redis).streamAck(consumer.streamKey(), consumer.groupName(), second);
    } finally {
      consumer.shutdown();
    }
  }

  private static final class TestConsumer extends AbstractStreamConsumer<String> {
    private final List<String> traceIds = new ArrayList<>();
    private final List<Integer> retries = new ArrayList<>();

    private TestConsumer(RedisService redisService) {
      super(redisService);
    }

    @Override
    protected String taskDisplayName() {
      return "简历分析";
    }

    @Override
    protected String streamKey() {
      return AsyncTaskStreamConstants.RESUME_ANALYZE_STREAM_KEY;
    }

    @Override
    protected String groupName() {
      return AsyncTaskStreamConstants.RESUME_ANALYZE_GROUP_NAME;
    }

    @Override
    protected String consumerPrefix() {
      return "test-";
    }

    @Override
    protected String threadName() {
      return "test-stream-consumer";
    }

    @Override
    protected String parsePayload(StreamMessageId messageId, Map<String, String> data) {
      return data.get(AsyncTaskStreamConstants.FIELD_RESUME_ID);
    }

    @Override
    protected String payloadIdentifier(String payload) {
      return payload;
    }

    @Override
    protected void processBusiness(String payload) {
      assertThat(Span.current().getSpanContext().isValid()).isTrue();
      traceIds.add(Span.current().getSpanContext().getTraceId());
      if ("41".equals(payload)) {
        throw new IllegalStateException("private HTTP response");
      }
    }

    @Override
    protected void retryMessage(String payload, int retryCount) {
      retries.add(retryCount);
    }

    @Override
    protected void markProcessing(String payload) {
    }

    @Override
    protected void markCompleted(String payload) {
    }

    @Override
    protected void markFailed(String payload, String error) {
      throw new AssertionError("Should retry the first failed delivery");
    }
  }
}

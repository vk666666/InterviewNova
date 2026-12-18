package interview.guide.common.ai.usage;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.metadata.DefaultUsage;
import org.springframework.ai.chat.metadata.EmptyUsage;
import org.springframework.ai.chat.metadata.Usage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.Embedding;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.embedding.EmbeddingRequest;
import org.springframework.ai.embedding.EmbeddingResponse;
import org.springframework.ai.embedding.EmbeddingResponseMetadata;
import reactor.core.publisher.Flux;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;
import reactor.test.StepVerifier;
import reactor.util.context.Context;

class UsageAccountingModelsTest {

  private static final Duration TIMEOUT = Duration.ofSeconds(5);
  private final Prompt prompt = new Prompt("hello");
  private final List<AiUsageEvent> events = new ArrayList<>();
  private final AiUsageRecorder recorder =
      new AiUsageRecorder(null, new AiUsageProperties(), null, event -> events.add((AiUsageEvent) event));
  private final ChatModel delegate = mock(ChatModel.class);
  private final ChatModel model = new UsageAccountingChatModel(delegate, recorder, null, "p", "configured");

  @AfterEach
  void clearThreadContext() {
    AiCallContext.clear();
    MDC.remove("traceId");
  }

  @Test
  @DisplayName("快照与关联 ID 作用域恢复外层上下文，并保留旧构造器")
  void restoresNestedContext() {
    AiCallContext.setUserId(7L);
    MDC.put("traceId", "outer");
    try (var scene = AiCallContext.withScene("outerScene");
         var run = AiCallContext.withAgentRun(9L);
         var correlation = AiCallContext.withCorrelationId("sample")) {
      var outside = AiCallContext.snapshot();
      assertThat(outside).isEqualTo(new AiCallContext.Snapshot(7L, "outerScene", 9L, "sample", "outer"));
      try (var ignored = AiCallContext.withSnapshot(new AiCallContext.Snapshot(3L, "voice", null))) {
        assertThat(AiCallContext.snapshot())
            .isEqualTo(new AiCallContext.Snapshot(3L, "voice", null, null, null));
      }
      assertThat(AiCallContext.snapshot()).isEqualTo(outside);
    }
    assertThat(AiCallContext.snapshot())
        .isEqualTo(new AiCallContext.Snapshot(7L, "chat", null, null, "outer"));
  }

  @Test
  @DisplayName("流式使用 Reactor 快照、及时恢复订阅线程并在完成前发布最后有效用量")
  void recordsBeforeCompletionWithReactorSnapshot() {
    var effective = new AiCallContext.Snapshot(2L, "generate", 8L, "sample-2", "reactor-trace");
    ChatResponse usage = response("actual", new DefaultUsage(3, 2, 7));
    ChatResponse empty = response("", new EmptyUsage());
    Scheduler worker = Schedulers.newSingle("usage-test");
    try {
      when(delegate.stream(prompt)).thenAnswer(invocation -> {
        assertThat(AiCallContext.snapshot()).isEqualTo(effective);
        return Flux.<ChatResponse>deferContextual(view -> {
          AiCallContext.Snapshot upstream = view.get(AiCallContext.REACTOR_CONTEXT_KEY);
          assertThat(upstream).isEqualTo(effective);
          assertThat(AiCallContext.userId()).isEqualTo(3L);
          return Flux.just(usage, empty);
        }).publishOn(worker).doOnComplete(() -> MDC.put("traceId", "unrelated-worker-trace"))
            .doFinally(signal -> MDC.remove("traceId"));
      });
      AiCallContext.setUserId(1L);
      Flux<ChatResponse> stream = model.stream(prompt);
      AiCallContext.setUserId(3L);
      StepVerifier.create(stream.contextWrite(Context.of(AiCallContext.REACTOR_CONTEXT_KEY, effective))
              .doOnComplete(() -> {
                assertThat(events).hasSize(1);
                assertThat(events.getFirst()).satisfies(event -> {
                  assertThat(event.userId()).isEqualTo(2L);
                  assertThat(event.agentRunId()).isEqualTo(8L);
                  assertThat(event.scene()).isEqualTo("generate");
                  assertThat(event.correlationId()).isEqualTo("sample-2");
                  assertThat(event.traceId()).isEqualTo("reactor-trace");
                  assertThat(event.model()).isEqualTo("actual");
                  assertThat(event.totalTokens()).isEqualTo(7);
                  assertThat(event.success()).isTrue();
                });
              }))
          .expectNext(usage, empty).expectComplete().verify(TIMEOUT);
      assertThat(AiCallContext.userId()).isEqualTo(3L);
    } finally {
      worker.dispose();
    }
  }

  @Test
  @DisplayName("重复订阅分别计量，取消先于上游取消回调且保留调用时归因")
  void recordsOneCancellationPerSubscription() {
    ChatResponse usage = response("actual", new DefaultUsage(1, 0));
    AtomicInteger cancellations = new AtomicInteger();
    when(delegate.stream(prompt)).thenReturn(Flux.just(usage).concatWith(Flux.never())
        .doOnCancel(() -> assertThat(events).hasSize(cancellations.incrementAndGet())));
    Flux<ChatResponse> stream;
    try (var ignored = AiCallContext.withCorrelationId("fallback")) {
      stream = model.stream(prompt);
    }
    for (int subscription = 0; subscription < 2; subscription++) {
      StepVerifier.create(stream).expectNext(usage).thenCancel().verify(TIMEOUT);
    }
    assertThat(cancellations.get()).isEqualTo(2);
    assertThat(events).hasSize(2).allSatisfy(event -> {
      assertThat(event.success()).isFalse();
      assertThat(event.errorKind()).isEqualTo("cancelled");
      assertThat(event.correlationId()).isEqualTo("fallback");
      assertThat(event.totalTokens()).isEqualTo(1);
    });
  }

  @Test
  @DisplayName("同步创建流和上游异步失败都在错误交付前计量，空 trace 保持未知")
  void recordsThrownAndSignalledErrorsBeforeDelivery() {
    IllegalStateException failure = new IllegalStateException("provider failure");
    when(delegate.stream(prompt)).thenThrow(failure)
        .thenReturn(Flux.<ChatResponse>defer(() -> {
          MDC.put("traceId", "unrelated");
          return Flux.error(failure);
        }));
    Flux<ChatResponse> stream = model.stream(prompt);
    for (String kind : List.of("IllegalStateException", "stream_error")) {
      StepVerifier.create(stream.doOnError(error -> {
        assertThat(events.getLast().errorKind()).isEqualTo(kind);
        assertThat(events.getLast().traceId()).isNull();
      })).expectErrorSatisfies(error -> assertThat(error).isSameAs(failure)).verify(TIMEOUT);
    }
    assertThat(events).hasSize(2);
  }

  @Test
  @DisplayName("同步聊天透传模型选项、采用响应模型并原样抛出调用取消异常")
  void recordsSyncCallsAndPassesThroughOptions() {
    ChatOptions options = mock(ChatOptions.class);
    ChatResponse response = response("actual", new DefaultUsage(0, 0));
    CancellationException failure = new CancellationException("cancelled");
    when(delegate.getDefaultOptions()).thenReturn(options);
    when(delegate.getOptions()).thenReturn(options);
    when(delegate.call(prompt)).thenReturn(response).thenThrow(failure);

    assertThat(model.getDefaultOptions()).isSameAs(options);
    assertThat(model.getOptions()).isSameAs(options);
    assertThat(model.call(prompt)).isSameAs(response);
    assertThatThrownBy(() -> model.call(prompt)).isSameAs(failure);
    assertThat(events).hasSize(2);
    assertThat(events.getFirst().model()).isEqualTo("actual");
    assertThat(events.getFirst().totalTokens()).isZero();
    assertThat(events.getLast().success()).isFalse();
    assertThat(events.getLast().errorKind()).isEqualTo("CancellationException");
  }

  @Test
  @DisplayName("嵌入文档经包装入口计量，空响应标记失败并保留响应模型和用量")
  void recordsDocumentAndEmptyEmbeddingResponses() {
    EmbeddingModel embeddingDelegate = mock(EmbeddingModel.class);
    EmbeddingModel embeddingModel =
        new UsageAccountingEmbeddingModel(embeddingDelegate, recorder, null, "p", "configured");
    Document document = new Document("document");
    EmbeddingRequest request = new EmbeddingRequest(List.of("text"), null);
    var metadata = new EmbeddingResponseMetadata("embed-actual", new DefaultUsage(4, 0));
    when(embeddingDelegate.getEmbeddingContent(document)).thenReturn("formatted");
    when(embeddingDelegate.call(any(EmbeddingRequest.class))).thenAnswer(invocation -> {
      EmbeddingRequest input = invocation.getArgument(0);
      if (input.getInstructions().equals(List.of("formatted"))) {
        assertThat(input.getOptions()).isNotNull();
        return new EmbeddingResponse(List.of(new Embedding(new float[] {1f}, 0)), metadata);
      }
      throw new AssertionError("unexpected document request");
    }).thenReturn(new EmbeddingResponse(List.of(), metadata)).thenReturn(null);

    assertThat(embeddingModel.embed(document)).containsExactly(1f);
    assertThat(embeddingModel.call(request).getResults()).isEmpty();
    assertThat(embeddingModel.call(request)).isNull();
    verify(embeddingDelegate).getEmbeddingContent(document);
    assertThat(events).hasSize(3);
    assertThat(events.getFirst().success()).isTrue();
    assertThat(events.get(1)).satisfies(event -> {
      assertThat(event.success()).isFalse();
      assertThat(event.errorKind()).isEqualTo("empty_response");
      assertThat(event.model()).isEqualTo("embed-actual");
      assertThat(event.totalTokens()).isEqualTo(4);
    });
    assertThat(events.getLast().success()).isFalse();
  }

  private static ChatResponse response(String model, Usage usage) {
    return new ChatResponse(List.of(), ChatResponseMetadata.builder().model(model).usage(usage).build());
  }
}

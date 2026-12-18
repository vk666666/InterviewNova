package interview.guide.modules.knowledgebase.service;

import interview.guide.common.ai.LlmProviderRegistry;
import interview.guide.common.ai.StructuredOutputInvoker;
import interview.guide.common.ai.usage.AiCallContext;
import interview.guide.common.exception.BusinessException;
import interview.guide.common.exception.ErrorCode;
import interview.guide.modules.knowledgebase.metrics.RagMetrics;
import interview.guide.modules.knowledgebase.service.RagRerankService.RerankOutput;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationHandler;
import io.micrometer.observation.ObservationRegistry;
import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.stubbing.OngoingStubbing;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.document.Document;
import org.springframework.core.io.DefaultResourceLoader;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class RagRerankServiceTest {

  @Mock
  private LlmProviderRegistry providerRegistry;
  @Mock
  private StructuredOutputInvoker invoker;
  @Mock
  private RagMetrics metrics;
  @Mock
  private ChatClient chatClient;

  private final List<Document> documents = Stream.of("one", "two", "three", "four")
      .map(id -> Document.builder().id(id).text("内容 " + id).build())
      .toList();

  @BeforeEach
  void setUp() {
    when(providerRegistry.getChatClientOrDefault(null)).thenReturn(chatClient);
  }

  @Test
  @DisplayName("只对前 N 个片段重排，传递完整调用归因且尾部保序")
  void reordersOnlyPrefixAndPropagatesContext() throws Exception {
    var captured = new AtomicReference<AiCallContext.Snapshot>();
    var payload = new AtomicReference<String>();
    stubInvocation().thenAnswer(invocation -> {
      captured.set(AiCallContext.snapshot());
      payload.set(invocation.getArgument(2));
      return new RerankOutput(List.of("two", "one"));
    });
    var service = newService(Duration.ofSeconds(5));
    var snapshot = new AiCallContext.Snapshot(7L, "generate", 11L, "sample-1", "trace-1");

    try (AiCallContext.Scope ignored = AiCallContext.withSnapshot(snapshot)) {
      assertThat(service.rerank("原问题", documents)).containsExactly(
          documents.get(1), documents.get(0), documents.get(2), documents.get(3));
      assertThat(AiCallContext.snapshot()).isEqualTo(snapshot);
    }

    assertThat(captured.get()).isEqualTo(snapshot);
    assertThat(payload.get()).contains("原问题", "内容 one", "内容 two")
        .doesNotContain("内容 three", "内容 four");
  }

  @Test
  @DisplayName("虚拟线程的结构化调用继承重排观察，重排结束后恢复检索父观察")
  void parentsStructuredCallUnderRerankAcrossThreads() throws Exception {
    var registry = ObservationRegistry.create();
    List<Observation.Context> stopped = new CopyOnWriteArrayList<>();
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
    var workerParent = new AtomicReference<Observation>();
    Thread request = Thread.currentThread();
    stubInvocation().thenAnswer(invocation -> {
      assertThat(Thread.currentThread()).isNotSameAs(request);
      assertThat(Thread.currentThread().isVirtual()).isTrue();
      workerParent.set(registry.getCurrentObservation());
      return Observation.createNotStarted("ai.structured_output", registry)
          .observe(() -> new RerankOutput(List.of("two", "one")));
    });
    var service = newService(Duration.ofSeconds(5), registry);
    var retrieval = Observation.start("rag.retrieve", registry);
    try (var ignored = retrieval.openScope()) {
      assertThat(service.rerank("原问题", documents)).startsWith(documents.get(1), documents.get(0));
      assertThat(registry.getCurrentObservation()).isSameAs(retrieval);
    } finally {
      retrieval.stop();
    }

    assertThat(stopped).extracting(Observation.Context::getName)
        .containsExactly("ai.structured_output", "rag.rerank", "rag.retrieve");
    assertThat(workerParent.get().getContext()).isSameAs(stopped.get(1));
    assertThat(stopped.getFirst().getParentObservation()).isSameAs(workerParent.get());
    assertThat(stopped.get(1).getParentObservation()).isSameAs(retrieval);
    assertThat(registry.getCurrentObservation()).isNull();
  }

  @ParameterizedTest
  @MethodSource("invalidOrders")
  @DisplayName("返回重复、未知、越出前 N 或缺失 ID 时保留原顺序")
  void rejectsInvalidIds(List<String> ids) throws Exception {
    stubInvocation().thenReturn(new RerankOutput(ids));

    assertThat(newService(Duration.ofSeconds(5)).rerank("原问题", documents)).isSameAs(documents);
    verify(metrics).recordRerankFallback("invalid_output");
  }

  private static Stream<List<String>> invalidOrders() {
    return Stream.of(List.of("one", "one"), List.of("one", "unknown"),
        List.of("one", "three"), List.of("two"));
  }

  @Test
  @DisplayName("结构化解析失败使用原顺序并记录指标")
  void fallsBackWhenStructuredInvocationFails() throws Exception {
    stubInvocation().thenThrow(
        new BusinessException(ErrorCode.KNOWLEDGE_BASE_QUERY_FAILED, "解析失败"));

    assertThat(newService(Duration.ofSeconds(5)).rerank("原问题", documents)).isSameAs(documents);
    verify(metrics).recordRerankFallback("error");
  }

  @Test
  @DisplayName("超时中断真实阻塞调用，主请求无需等待模型线程退出")
  void cancelsBlockingCallWithoutWaitingForWorkerExit() throws Exception {
    var interrupted = new CountDownLatch(1);
    var releaseWorker = new CountDownLatch(1);
    var workerFinished = new CountDownLatch(1);
    stubInvocation().thenAnswer(invocation -> {
      try {
        releaseWorker.await();
      } catch (InterruptedException e) {
        interrupted.countDown();
        releaseWorker.await();
      } finally {
        workerFinished.countDown();
      }
      return new RerankOutput(List.of("two", "one"));
    });
    var service = newService(Duration.ofMillis(500));

    try {
      assertTimeoutPreemptively(Duration.ofSeconds(3), () -> {
        assertThat(service.rerank("原问题", documents)).isSameAs(documents);
      });
      assertThat(interrupted.await(2, TimeUnit.SECONDS)).isTrue();
      assertThat(workerFinished.getCount()).isEqualTo(1);
      verify(metrics).recordRerankFallback("timeout");
    } finally {
      releaseWorker.countDown();
    }
    assertThat(workerFinished.await(2, TimeUnit.SECONDS)).isTrue();
  }

  private OngoingStubbing<RerankOutput> stubInvocation() {
    return when(invoker.<RerankOutput>invoke(eq(chatClient), anyString(), anyString(),
        any(), eq(ErrorCode.KNOWLEDGE_BASE_QUERY_FAILED), anyString(), eq("rag_rerank"), any()));
  }

  private RagRerankService newService(Duration timeout) throws IOException {
    return new RagRerankService(
        providerRegistry, invoker, metrics, rerankProperties(timeout), new DefaultResourceLoader());
  }

  private RagRerankService newService(Duration timeout, ObservationRegistry registry)
      throws IOException {
    return new RagRerankService(providerRegistry, invoker, metrics, rerankProperties(timeout),
        new DefaultResourceLoader(), registry);
  }

  private KnowledgeBaseQueryProperties rerankProperties(Duration timeout) {
    var properties = new KnowledgeBaseQueryProperties();
    properties.getRerank().setRerankCandidates(2);
    properties.getRerank().setTimeout(timeout);
    return properties;
  }
}

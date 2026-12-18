package interview.guide.modules.knowledgebase.service;

import interview.guide.common.ai.LlmProviderRegistry;
import interview.guide.common.ai.StructuredOutputInvoker;
import interview.guide.common.ai.usage.AiCallContext;
import interview.guide.common.exception.ErrorCode;
import interview.guide.common.log.ErrorLogSanitizer;
import interview.guide.common.observability.AiObservations;
import interview.guide.modules.knowledgebase.metrics.RagMetrics;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.prompt.PromptTemplate;
import org.springframework.ai.converter.BeanOutputConverter;
import org.springframework.ai.document.Document;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.ResourceLoader;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

@Service
@Slf4j
public class RagRerankService {

  private static final String PROMPT = "classpath:prompts/knowledgebase-query-rerank.st";

  private final LlmProviderRegistry providerRegistry;
  private final StructuredOutputInvoker invoker;
  private final RagMetrics metrics;
  private final ObservationRegistry observations;
  private final int rerankCandidates;
  private final Duration timeout;
  private final String systemPrompt;
  private final ObjectMapper objectMapper = new ObjectMapper();
  private final BeanOutputConverter<RerankOutput> converter =
      new BeanOutputConverter<>(RerankOutput.class);

  public RagRerankService(LlmProviderRegistry providerRegistry, StructuredOutputInvoker invoker,
      RagMetrics metrics, KnowledgeBaseQueryProperties properties, ResourceLoader resourceLoader)
      throws IOException {
    this(providerRegistry, invoker, metrics, properties, resourceLoader, ObservationRegistry.NOOP);
  }

  @Autowired
  public RagRerankService(LlmProviderRegistry providerRegistry, StructuredOutputInvoker invoker,
      RagMetrics metrics, KnowledgeBaseQueryProperties properties, ResourceLoader resourceLoader,
      ObservationRegistry observations) throws IOException {
    this.providerRegistry = providerRegistry;
    this.invoker = invoker;
    this.metrics = metrics;
    this.observations = observations;
    this.rerankCandidates = properties.getRerank().getRerankCandidates();
    this.timeout = properties.getRerank().getTimeout();
    this.systemPrompt = new PromptTemplate(
        resourceLoader.getResource(PROMPT).getContentAsString(StandardCharsets.UTF_8))
        .render(Map.of("format", converter.getFormat()));
  }

  public List<Document> rerank(String question, List<Document> documents) {
    int prefixSize = Math.min(rerankCandidates, documents.size());
    if (prefixSize < 2) {
      return documents;
    }
    return AiObservations.observe(observations, "rag.rerank", Map.of(), Map.of(),
        () -> rerankPrefix(question, documents, prefixSize));
  }

  private List<Document> rerankPrefix(String question, List<Document> documents, int prefixSize) {
    AiCallContext.Snapshot snapshot = AiCallContext.snapshot();
    FutureTask<List<Document>> task = new FutureTask<>(AiObservations.propagate(observations, () -> {
      try (AiCallContext.Scope ignored = AiCallContext.withSnapshot(snapshot)) {
        List<Document> prefix = documents.subList(0, prefixSize);
        return applyOrder(documents, prefix, invoke(question, prefix));
      }
    }));
    Thread.ofVirtual().name("rag-rerank").start(task);
    try {
      List<Document> ranked = task.get(timeout.toNanos(), TimeUnit.NANOSECONDS);
      if (ranked != null) {
        return ranked;
      }
      recordFallback("invalid_output");
    } catch (TimeoutException e) {
      task.cancel(true);
      recordFallback("timeout");
    } catch (InterruptedException e) {
      task.cancel(true);
      Thread.currentThread().interrupt();
      recordFallback("interrupted");
    } catch (ExecutionException e) {
      recordFallback("error");
      Throwable cause = e.getCause();
      log.warn("RAG 重排失败: {}", ErrorLogSanitizer.summarize(cause),
          ErrorLogSanitizer.forLogging(cause));
    }
    return documents;
  }

  private void recordFallback(String reason) {
    metrics.recordRerankFallback(reason);
    Observation current = observations.getCurrentObservation();
    if (current != null && "rag.rerank".equals(current.getContext().getName())) {
      current.lowCardinalityKeyValue("fallback", reason);
    }
  }

  private RerankOutput invoke(String question, List<Document> prefix) {
    List<Candidate> candidates = prefix.stream()
        .map(doc -> new Candidate(doc.getId(), doc.getText()))
        .toList();
    String payload = objectMapper.writeValueAsString(Map.of(
        "question", question, "candidates", candidates)).replace("<", "\\u003c");
    String userPrompt = "<data-boundary>\n" + payload + "\n</data-boundary>";
    return invoker.invoke(providerRegistry.getChatClientOrDefault(null), systemPrompt, userPrompt,
        converter, ErrorCode.KNOWLEDGE_BASE_QUERY_FAILED, "知识库重排失败：", "rag_rerank", log);
  }

  private static List<Document> applyOrder(
      List<Document> documents, List<Document> prefix, RerankOutput output) {
    if (output == null || output.orderedIds() == null
        || output.orderedIds().size() != prefix.size()) {
      return null;
    }
    Map<String, Document> remaining = new HashMap<>();
    prefix.forEach(doc -> remaining.put(doc.getId(), doc));
    List<Document> ranked = new ArrayList<>(documents.size());
    for (String id : output.orderedIds()) {
      Document doc = remaining.remove(id);
      if (doc == null) {
        return null;
      }
      ranked.add(doc);
    }
    ranked.addAll(documents.subList(prefix.size(), documents.size()));
    return ranked;
  }

  public record RerankOutput(List<String> orderedIds) {}

  private record Candidate(String id, String text) {}
}

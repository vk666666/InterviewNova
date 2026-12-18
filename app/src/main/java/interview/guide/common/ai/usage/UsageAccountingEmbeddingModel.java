package interview.guide.common.ai.usage;

import java.util.List;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.metadata.Usage;
import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.Embedding;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.embedding.EmbeddingOptions;
import org.springframework.ai.embedding.EmbeddingRequest;
import org.springframework.ai.embedding.EmbeddingResponse;
import org.springframework.ai.embedding.EmbeddingResponseMetadata;

/**
 * 通过模型的 call 入口计量每次向量化请求。
 */
@Slf4j
public class UsageAccountingEmbeddingModel implements EmbeddingModel {

  private final EmbeddingModel delegate;
  private final AiUsageRecorder recorder;
  private final AiQuotaGuard quotaGuard;
  private final String providerId;
  private final String model;

  public UsageAccountingEmbeddingModel(EmbeddingModel delegate, AiUsageRecorder recorder,
      AiQuotaGuard quotaGuard, String providerId, String model) {
    this.delegate = delegate;
    this.recorder = recorder;
    this.quotaGuard = quotaGuard;
    this.providerId = providerId;
    this.model = model;
  }

  @Override
  public EmbeddingResponse call(EmbeddingRequest request) {
    AiCallContext.Snapshot context = AiCallContext.snapshot();
    if (quotaGuard != null) {
      quotaGuard.checkUserQuota(context.userId());
    }
    long started = System.nanoTime();
    EmbeddingResponse response;
    try {
      response = delegate.call(request);
    } catch (RuntimeException | Error error) {
      record(context, started, model, null, false, UsageAccountingChatModel.errorKind(error));
      throw error;
    }
    recordResponse(context, started, response);
    return response;
  }

  @Override
  public float[] embed(Document document) {
    EmbeddingRequest request = new EmbeddingRequest(List.of(delegate.getEmbeddingContent(document)),
        EmbeddingOptions.builder().build());
    EmbeddingResponse response = call(request);
    List<Embedding> results = response == null ? null : response.getResults();
    if (results == null || results.isEmpty() || results.getFirst() == null) {
      return new float[0];
    }
    float[] output = results.getFirst().getOutput();
    return output == null ? new float[0] : output;
  }

  @Override
  public String getEmbeddingContent(Document document) {
    return delegate.getEmbeddingContent(document);
  }

  @Override
  public int dimensions() {
    return delegate.dimensions();
  }

  private void recordResponse(AiCallContext.Snapshot context, long started,
      EmbeddingResponse response) {
    String actualModel = model;
    Usage usage = null;
    boolean success = false;
    try {
      if (response != null) {
        EmbeddingResponseMetadata metadata = response.getMetadata();
        if (metadata != null) {
          String value = metadata.getModel();
          if (value != null && !value.isBlank()) {
            actualModel = value;
          }
          usage = metadata.getUsage();
        }
      }
    } catch (RuntimeException error) {
      log.warn("读取向量化响应计量信息失败: provider={}, model={}", providerId, model, error);
    }
    try {
      success = hasEmbeddingResults(response);
    } catch (RuntimeException error) {
      log.warn("检查向量化响应结果失败: provider={}, model={}", providerId, model, error);
    }
    record(context, started, actualModel, usage, success, success ? null : "empty_response");
  }

  private void record(AiCallContext.Snapshot context, long started, String actualModel,
      Usage usage, boolean success, String errorKind) {
    try {
      recorder.recordEmbedding(providerId, actualModel, context.userId(), context.agentRunId(),
          usage, UsageAccountingChatModel.elapsedMs(started), success, errorKind, context.traceId(),
          context.correlationId());
    } catch (RuntimeException error) {
      log.warn("向量化用量计量异常: provider={}, model={}", providerId, actualModel, error);
    }
  }

  private static boolean hasEmbeddingResults(EmbeddingResponse response) {
    List<Embedding> results = response == null ? null : response.getResults();
    return results != null && !results.isEmpty() && results.stream().allMatch(embedding -> {
      float[] output = embedding == null ? null : embedding.getOutput();
      return output != null && output.length > 0;
    });
  }
}

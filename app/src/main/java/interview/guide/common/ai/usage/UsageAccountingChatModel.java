package interview.guide.common.ai.usage;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.metadata.Usage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;
import reactor.core.publisher.Flux;

/**
 * 在模型层计量同步与流式调用，并在调用前校验配额。
 */
@Slf4j
public class UsageAccountingChatModel implements ChatModel {

  private final ChatModel delegate;
  private final AiUsageRecorder recorder;
  private final AiQuotaGuard quotaGuard;
  private final String providerId;
  private final String model;

  public UsageAccountingChatModel(ChatModel delegate, AiUsageRecorder recorder,
      AiQuotaGuard quotaGuard, String providerId, String model) {
    this.delegate = delegate;
    this.recorder = recorder;
    this.quotaGuard = quotaGuard;
    this.providerId = providerId;
    this.model = model;
  }

  @Override
  public ChatResponse call(Prompt prompt) {
    AiCallContext.Snapshot context = AiCallContext.snapshot();
    checkQuota(context);
    CallUsage accounting = new CallUsage(context);
    ChatResponse response;
    try {
      response = delegate.call(prompt);
    } catch (RuntimeException | Error error) {
      accounting.finish(false, errorKind(error));
      throw error;
    }
    accounting.capture(response);
    accounting.finish(true, null);
    return response;
  }

  @Override
  public Flux<ChatResponse> stream(Prompt prompt) {
    AiCallContext.Snapshot captured = AiCallContext.snapshot();
    return Flux.deferContextual(view -> {
      AiCallContext.Snapshot context = view.getOrDefault(AiCallContext.REACTOR_CONTEXT_KEY, captured);
      checkQuota(context);
      CallUsage accounting = new CallUsage(context);
      Flux<ChatResponse> source;
      try (AiCallContext.Scope ignored = AiCallContext.withSnapshot(context)) {
        source = delegate.stream(prompt);
        if (source == null) {
          throw new IllegalStateException("Chat model returned null stream");
        }
      } catch (RuntimeException | Error error) {
        accounting.finish(false, errorKind(error));
        return Flux.error(error);
      }
      return source
          .contextWrite(upstream -> upstream.put(AiCallContext.REACTOR_CONTEXT_KEY, context))
          .doOnNext(accounting::capture)
          .doOnComplete(() -> accounting.finish(true, null))
          .doOnError(error -> accounting.finish(false, "stream_error"))
          .doOnCancel(() -> accounting.finish(false, "cancelled"));
    });
  }

  @Override
  public ChatOptions getDefaultOptions() {
    return delegate.getDefaultOptions();
  }

  @Override
  public ChatOptions getOptions() {
    return delegate.getOptions();
  }

  private void checkQuota(AiCallContext.Snapshot context) {
    if (quotaGuard != null) {
      quotaGuard.checkUserQuota(context.userId());
    }
  }

  private record ResponseUsage(String model, Usage usage) {
  }

  private final class CallUsage {
    private final AiCallContext.Snapshot context;
    private final long started = System.nanoTime();
    private final AtomicReference<ResponseUsage> latest =
        new AtomicReference<>(new ResponseUsage(model, null));
    private boolean recorded;

    private CallUsage(AiCallContext.Snapshot context) {
      this.context = context;
    }

    private void capture(ChatResponse response) {
      try {
        ChatResponseMetadata metadata = response == null ? null : response.getMetadata();
        if (metadata == null) {
          return;
        }
        String actualModel = metadata.getModel();
        if (actualModel != null && !actualModel.isBlank()) {
          latest.updateAndGet(previous -> new ResponseUsage(actualModel, previous.usage()));
        }
        Usage usage = metadata.getUsage();
        if (AiUsageRecorder.hasUsage(usage)) {
          latest.updateAndGet(previous -> new ResponseUsage(previous.model(), usage));
        }
      } catch (RuntimeException error) {
        log.warn("读取聊天响应计量信息失败: provider={}, model={}", providerId, model, error);
      }
    }

    // 取消可能与上游终态并发，终态回调须等先进入的计量完成。
    private synchronized void finish(boolean success, String errorKind) {
      if (recorded) {
        return;
      }
      recorded = true;
      ResponseUsage values = latest.get();
      try {
        recorder.recordChat(providerId, values.model(), context.userId(), context.scene(),
            context.agentRunId(), values.usage(), elapsedMs(started), success, errorKind,
            context.traceId(), context.correlationId());
      } catch (RuntimeException error) {
        log.warn("聊天用量计量异常: provider={}, model={}", providerId, values.model(), error);
      }
    }
  }

  static long elapsedMs(long started) {
    return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
  }

  static String errorKind(Throwable error) {
    String name = error.getClass().getSimpleName();
    return name.isEmpty() ? "error" : name;
  }
}

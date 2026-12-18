package interview.guide.modules.interviewcoach.service;

import interview.guide.common.ai.LlmProviderRegistry;
import interview.guide.common.ai.PromptSecurityConstants;
import interview.guide.common.ai.usage.AiCallContext;
import interview.guide.common.exception.BusinessException;
import interview.guide.common.exception.ErrorCode;
import interview.guide.common.model.AsyncTaskStatus;
import interview.guide.common.observability.AiObservations;
import interview.guide.modules.interview.model.InterviewDetailDTO;
import interview.guide.modules.interview.model.InterviewSessionEntity.SessionStatus;
import interview.guide.modules.interview.service.InterviewHistoryService;
import interview.guide.modules.interviewcoach.AgentRunPersistenceService;
import interview.guide.modules.interviewcoach.AgentRunPersistenceService.RunUsage;
import interview.guide.modules.interviewcoach.AgentRunPersistenceService.StepResult;
import interview.guide.modules.interviewcoach.CoachProperties;
import interview.guide.modules.interviewcoach.model.AgentRunResponse;
import interview.guide.modules.interviewcoach.model.AgentStepType;
import interview.guide.modules.interviewcoach.service.CoachUsageCollector.UsageTotals;
import interview.guide.modules.knowledgebase.model.KnowledgeBaseEntity;
import interview.guide.modules.knowledgebase.model.VectorStatus;
import interview.guide.modules.knowledgebase.repository.KnowledgeBaseRepository;
import interview.guide.modules.knowledgebase.service.KnowledgeBaseQueryService;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import jakarta.annotation.PreDestroy;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import org.springframework.ai.chat.client.ChatClientAttributes;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.PromptTemplate;
import org.springframework.ai.tool.execution.ToolExecutionException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

@Service
@Slf4j
@RequiredArgsConstructor(onConstructor_ = @Autowired)
public class InterviewCoachService {

  private static final int SUMMARY_LIMIT = 1024;
  private static final String TIMEOUT_ERROR = "面试复盘超时";
  private static final String SYSTEM_PROMPT = new PromptTemplate(
      new ClassPathResource("prompts/interview-coach-system.st")).render()
      + PromptSecurityConstants.ANTI_INJECTION_INSTRUCTION;

  private final InterviewHistoryService historyService;
  private final KnowledgeBaseRepository knowledgeBases;
  private final KnowledgeBaseQueryService retrieval;
  private final LlmProviderRegistry providers;
  private final ObjectMapper json;
  private final AgentRunPersistenceService runs;
  private final CoachUsageCollector usageCollector;
  private final CoachProperties properties;
  private final ObservationRegistry observations;
  private final ExecutorService calls = Executors.newThreadPerTaskExecutor(
      Thread.ofVirtual().name("interview-coach-", 0).factory());

  public InterviewCoachService(InterviewHistoryService historyService,
      KnowledgeBaseRepository knowledgeBases, KnowledgeBaseQueryService retrieval,
      LlmProviderRegistry providers, ObjectMapper json, AgentRunPersistenceService runs,
      CoachUsageCollector usageCollector, CoachProperties properties) {
    this(historyService, knowledgeBases, retrieval, providers, json, runs, usageCollector,
        properties, ObservationRegistry.NOOP);
  }

  @PreDestroy
  void shutdown() {
    // Waiting for executor.close() could block on a provider that ignores interruption.
    calls.shutdownNow();
  }

  public AgentRunResponse create(Long userId, String sessionId) {
    return AiObservations.observe(observations, "agent.run", Map.of(), Map.of(),
        () -> executeRun(userId, sessionId));
  }

  private AgentRunResponse executeRun(Long userId, String sessionId) {
    InterviewDetailDTO detail = historyService.getInterviewDetail(sessionId);
    requireReport(detail);
    List<Long> kbIds = detail.knowledgeBaseId() != null
        ? List.of(detail.knowledgeBaseId())
        : knowledgeBases.findByVectorStatusOrderByUploadedAtDesc(VectorStatus.COMPLETED).stream()
            .map(KnowledgeBaseEntity::getId).toList();
    var requestContext = AiCallContext.snapshot();
    Observation runObservation = observations.getCurrentObservation();
    boolean observingRun = runObservation != null
        && "agent.run".equals(runObservation.getContext().getName());
    // An attribution snapshot can predate the run span, especially when it starts a root trace.
    String traceId = observingRun ? MDC.get("traceId") : null;
    if (traceId == null || traceId.isBlank()) {
      traceId = requestContext.traceId();
    }
    long started = System.nanoTime();
    Long runId = runs.start(detail.sessionId(), userId, traceId);
    var execution = new RunExecution(runId, started, properties.getTimeout());
    var userContext = new AiCallContext.Snapshot(userId, requestContext.scene(),
        requestContext.agentRunId(), requestContext.correlationId(), traceId);
    try (var request = AiCallContext.withSnapshot(userContext);
         var agent = AiCallContext.withAgentRun(runId);
         var scene = AiCallContext.withScene("agent")) {
      String plan = null;
      String error = null;
      try {
        var tools = new InterviewCoachTools(detail, kbIds, retrieval, json);
        plan = generate(execution, tools);
        execution.checkDeadline();
      } catch (BusinessException e) {
        plan = null;
        error = e.getMessage();
      } catch (RuntimeException e) {
        plan = null;
        error = "生成面试复盘失败";
        log.warn("复盘 run {} 执行失败，异常类型 {}", runId, e.getClass().getSimpleName());
      }
      AgentRunResponse response = runs.finish(runId, plan, error);
      if (observingRun) {
        runObservation.lowCardinalityKeyValue("outcome", error == null ? "success" : "failure");
      }
      return response;
    } finally {
      if (execution.interrupted) {
        Thread.currentThread().interrupt();
      }
    }
  }

  private static void requireReport(InterviewDetailDTO detail) {
    if (AsyncTaskStatus.FAILED.name().equals(detail.evaluateStatus())) {
      throw new BusinessException(ErrorCode.INTERVIEW_EVALUATION_FAILED, "面试评估失败，暂无报告");
    }
    boolean hasReport = SessionStatus.EVALUATED.name().equals(detail.status())
        || (SessionStatus.COMPLETED.name().equals(detail.status())
            && AsyncTaskStatus.COMPLETED.name().equals(detail.evaluateStatus()));
    if (!hasReport || detail.overallScore() == null) {
      throw new BusinessException(ErrorCode.INTERVIEW_NOT_COMPLETED, "面试尚未完成评估，暂无报告");
    }
  }

  private String generate(RunExecution execution, InterviewCoachTools tools) {
    List<Message> history = new ArrayList<>();
    history.add(new SystemMessage(SYSTEM_PROMPT));
    history.add(new UserMessage(tools.initialMessage()));
    for (int round = 1; round <= properties.getMaxRounds(); round++) {
      execution.checkBudget();
      List<Message> messages = List.copyOf(history);
      ChatResponse response = execution.step(AgentStepType.MODEL, "interviewCoach",
          "第 " + round + " 轮，消息数 " + messages.size(), true,
          // Spring AI 2.0.0 OpenAiChatModel resolves definitions only. The advisor is
          // the automatic execution layer. Disable it on every request using callbacks.
          () -> providers.getPlainChatClient().prompt()
              .messages(messages)
              .tools(tools.callbacks())
              .advisors(spec -> spec.param(
                  ChatClientAttributes.TOOL_CALLING_ADVISOR_AUTO_REGISTER.getKey(), false))
              .call().chatResponse(),
          InterviewCoachService::summarizeModel);
      AssistantMessage assistant = response.getResult().getOutput();
      if (!assistant.hasToolCalls()) {
        String answer = assistant.getText().replace("\u0000", "").strip();
        return tools.hasKnowledgeBase() ? answer : InterviewCoachTools.NO_KNOWLEDGE + "\n\n" + answer;
      }

      var results = new ArrayList<ToolResponseMessage.ToolResponse>();
      for (var call : assistant.getToolCalls()) {
        execution.checkBudget();
        String name = call.name() == null || call.name().isBlank() ? "unknown" : call.name();
        String arguments = call.arguments();
        boolean expectsUsage = InterviewCoachTools.SEARCH.equals(name) && tools.hasKnowledgeBase();
        String result = execution.step(AgentStepType.TOOL, name, arguments, expectsUsage,
            () -> tools.call(name, arguments), Function.identity());
        results.add(new ToolResponseMessage.ToolResponse(call.id(), name, result));
      }
      history.add(assistant);
      history.add(ToolResponseMessage.builder().responses(results).build());
    }
    throw failed("面试复盘已达到最大模型轮次");
  }

  private static String summarizeModel(ChatResponse response) {
    var generation = response == null ? null : response.getResult();
    var assistant = generation == null ? null : generation.getOutput();
    if (assistant != null) {
      if (assistant.hasToolCalls()) {
        return "请求工具 " + assistant.getToolCalls().stream()
            .map(call -> Objects.toString(call.name(), "unknown")).toList();
      }
      String text = assistant.getText();
      if (text != null && !text.replace("\u0000", "").isBlank()) {
        return text;
      }
    }
    throw failed("模型未返回学习计划");
  }

  private static BusinessException failed(String reason) {
    return new BusinessException(ErrorCode.AI_AGENT_RUN_FAILED, reason);
  }

  private static Map<String, String> stepTags(AgentStepType type, String name) {
    if (type == AgentStepType.MODEL) {
      return Map.of("step.type", "model");
    }
    String tool = switch (name) {
      case InterviewCoachTools.REPORT, InterviewCoachTools.SEARCH -> name;
      default -> "unknown";
    };
    return Map.of("step.type", "tool", "tool", tool);
  }

  /** The request thread owns all step/terminal writes. Workers only return values. */
  private final class RunExecution {

    private final Long runId;
    private final long started;
    private final long timeoutNanos;
    private UsageTotals totals = UsageTotals.NONE;
    private int stepIndex;
    private boolean interrupted;

    private RunExecution(Long runId, long started, Duration timeout) {
      this.runId = runId;
      this.started = started;
      this.timeoutNanos = timeout.toNanos();
    }

    private long remainingNanos() {
      return timeoutNanos - (System.nanoTime() - started);
    }

    private void checkDeadline() {
      if (remainingNanos() <= 0) {
        throw failed(TIMEOUT_ERROR);
      }
    }

    private void checkBudget() {
      if (totals.knownTokens() >= properties.getMaxTokens()) {
        throw failed("面试复盘已达到已知 Token 预算");
      }
    }

    private <T> T step(AgentStepType type, String name, String input, boolean expectsUsage,
                       Callable<T> task, Function<T, String> summarize) {
      long stepStart = System.nanoTime();
      T result = null;
      String output = null;
      BusinessException failure = null;
      UsageTotals usage;
      var meter = usageCollector.open(runId);
      try (meter) {
        try (var correlation = AiCallContext.withCorrelationId(meter.correlationId())) {
          result = AiObservations.observe(observations, "agent.step", stepTags(type, name),
              Map.of("step.index", Integer.toString(++stepIndex)), () -> await(type, task));
        }
        output = summarize.apply(result);
      } catch (BusinessException e) {
        failure = e;
      } catch (RuntimeException e) {
        failure = operationFailure(type, e);
      }
      usage = meter.snapshot();
      if (!usage.hasCalls() && result instanceof ChatResponse response
          && response.getMetadata() != null) {
        usage = UsageTotals.from(response.getMetadata().getUsage());
      }
      if (expectsUsage && (!usage.hasCalls() || (failure != null
          && (interrupted || TIMEOUT_ERROR.equals(failure.getMessage()))))) {
        usage = usage.plus(UsageTotals.UNKNOWN);
      }
      totals = totals.plus(usage);
      var step = new StepResult(type, InterviewCoachTools.truncate(name, 128),
          InterviewCoachTools.truncate(input, SUMMARY_LIMIT),
          InterviewCoachTools.truncate(output, SUMMARY_LIMIT),
          TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - stepStart),
          usage.prompt(), usage.completion(), failure == null ? null : failure.getMessage());
      runs.append(runId, step, new RunUsage(totals.prompt(), totals.completion(), totals.cost()));
      if (failure != null) {
        throw failure;
      }
      return result;
    }

    private <T> T await(AgentStepType type, Callable<T> task) {
      checkDeadline();
      var context = AiCallContext.snapshot();
      Future<T> future = calls.submit(AiObservations.propagate(observations, () -> {
        try (var scope = AiCallContext.withSnapshot(context)) {
          checkDeadline();
          return task.call();
        }
      }));
      try {
        T value = future.get(Math.max(0, remainingNanos()), TimeUnit.NANOSECONDS);
        checkDeadline();
        return value;
      } catch (TimeoutException e) {
        future.cancel(true);
        throw failed(TIMEOUT_ERROR);
      } catch (InterruptedException e) {
        future.cancel(true);
        interrupted = true;
        throw failed("面试复盘已中断");
      } catch (ExecutionException e) {
        throw operationFailure(type, e.getCause());
      }
    }

    private BusinessException operationFailure(AgentStepType type, Throwable failure) {
      Throwable cause = failure instanceof ToolExecutionException toolError
          ? toolError.getCause() : failure;
      if (cause instanceof BusinessException business
          && Objects.equals(business.getCode(), ErrorCode.AI_AGENT_RUN_FAILED.getCode())) {
        return business;
      }
      if (cause instanceof BusinessException business
          && Objects.equals(business.getCode(), ErrorCode.AI_USAGE_QUOTA_EXCEEDED.getCode())) {
        return failed(ErrorCode.AI_USAGE_QUOTA_EXCEEDED.getMessage());
      }
      log.warn("复盘 run {} 的 {} 步骤失败，异常类型 {}",
          runId, type, cause.getClass().getSimpleName());
      return failed((type == AgentStepType.MODEL ? "模型调用失败" : "工具执行失败")
          + " (" + cause.getClass().getSimpleName() + ")");
    }
  }
}

package interview.guide.modules.interviewcoach.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import interview.guide.common.ai.LlmProviderRegistry;
import interview.guide.common.ai.usage.AiCallContext;
import interview.guide.common.ai.usage.AiUsageEvent;
import interview.guide.common.exception.BusinessException;
import interview.guide.common.exception.ErrorCode;
import interview.guide.modules.interview.model.InterviewDetailDTO;
import interview.guide.modules.interview.model.InterviewDetailDTO.AnswerDetailDTO;
import interview.guide.modules.interview.service.InterviewHistoryService;
import interview.guide.modules.interviewcoach.AgentRunPersistenceService;
import interview.guide.modules.interviewcoach.CoachProperties;
import interview.guide.modules.interviewcoach.model.AgentRunEntity;
import interview.guide.modules.interviewcoach.model.AgentRunStatus;
import interview.guide.modules.interviewcoach.model.AgentStepEntity;
import interview.guide.modules.interviewcoach.model.AgentStepResponse;
import interview.guide.modules.interviewcoach.model.AgentStepType;
import interview.guide.modules.interviewcoach.repository.AgentRunRepository;
import interview.guide.modules.interviewcoach.repository.AgentStepRepository;
import interview.guide.modules.knowledgebase.model.KnowledgeBaseEntity;
import interview.guide.modules.knowledgebase.model.VectorStatus;
import interview.guide.modules.knowledgebase.repository.KnowledgeBaseRepository;
import interview.guide.modules.knowledgebase.service.KnowledgeBaseQueryService;
import interview.guide.modules.knowledgebase.service.RagQueryExecution;
import interview.guide.modules.knowledgebase.service.RagQueryExecution.RetrievedDoc;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationHandler;
import io.micrometer.observation.ObservationRegistry;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.AssistantMessage.ToolCall;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.metadata.DefaultUsage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.test.util.ReflectionTestUtils;
import tools.jackson.databind.json.JsonMapper;

class InterviewCoachServiceTest {

  private static final Long USER_ID = 7L;
  private static final Long RUN_ID = 41L;
  private static final String SESSION = "completed-session";

  private final InterviewHistoryService history = mock(InterviewHistoryService.class);
  private final KnowledgeBaseRepository knowledge = mock(KnowledgeBaseRepository.class);
  private final KnowledgeBaseQueryService retrieval = mock(KnowledgeBaseQueryService.class);
  private final LlmProviderRegistry providers = mock(LlmProviderRegistry.class);
  private final AgentRunRepository runRepo = mock(AgentRunRepository.class);
  private final AgentStepRepository stepRepo = mock(AgentStepRepository.class);
  private final CoachUsageCollector usage = new CoachUsageCollector();
  private final CoachProperties config = new CoachProperties();
  private final List<AgentStepEntity> savedSteps = new ArrayList<>();
  private final AgentRunPersistenceService persistence =
      new AgentRunPersistenceService(runRepo, stepRepo);
  private final InterviewCoachService coach = new InterviewCoachService(
      history, knowledge, retrieval, providers, JsonMapper.builder().build(),
      persistence, usage, config);

  @BeforeEach
  void setUp() {
    when(history.getInterviewDetail(SESSION)).thenReturn(report(33L));
    when(runRepo.save(any(AgentRunEntity.class))).thenAnswer(invocation -> {
      AgentRunEntity run = invocation.getArgument(0);
      ReflectionTestUtils.setField(run, "id", RUN_ID);
      when(runRepo.lockById(RUN_ID)).thenReturn(Optional.of(run));
      return run;
    });
    when(stepRepo.save(any(AgentStepEntity.class))).thenAnswer(invocation -> {
      AgentStepEntity step = invocation.getArgument(0);
      savedSteps.add(step);
      return step;
    });
    when(stepRepo.findByRunIdInOrderByRunIdAscStepIndexAsc(List.of(RUN_ID)))
        .thenAnswer(invocation -> List.copyOf(savedSteps));
  }

  @AfterEach
  void close() {
    coach.shutdown();
    AiCallContext.clear();
  }

  @Test
  @DisplayName("先开启 run 作用域再持久化 traceId，模型和工具观测继承各自的步骤")
  void parentsModelAndToolWorkAndPersistsTraceId() {
    var registry = ObservationRegistry.create();
    List<Observation.Context> stopped = new CopyOnWriteArrayList<>();
    String traceId = "1234567890abcdef1234567890abcdef";
    registry.observationConfig().observationHandler(new ObservationHandler<Observation.Context>() {
      @Override
      public boolean supportsContext(Observation.Context context) {
        return true;
      }

      @Override
      public void onScopeOpened(Observation.Context context) {
        if ("agent.run".equals(context.getName())) {
          MDC.put("traceId", traceId);
        }
      }

      @Override
      public void onScopeClosed(Observation.Context context) {
        if ("agent.run".equals(context.getName())) {
          MDC.remove("traceId");
        }
      }

      @Override
      public void onStop(Observation.Context context) {
        stopped.add(context);
      }
    });
    Thread request = Thread.currentThread();
    List<Observation> modelParents = new CopyOnWriteArrayList<>();
    var toolParent = new AtomicReference<Observation>();
    String untrustedTool = "untrusted-tool-name-from-model";
    when(script().call(any(Prompt.class))).thenAnswer(invocation -> {
      assertThat(Thread.currentThread()).isNotSameAs(request);
      assertThat(Thread.currentThread().isVirtual()).isTrue();
      assertThat(AiCallContext.snapshot().traceId()).isEqualTo(traceId);
      modelParents.add(registry.getCurrentObservation());
      return Observation.createNotStarted("gen_ai.test_model", registry).observe(() ->
          modelParents.size() == 1 ? searchCall()
              : toolCalls(new ToolCall("unknown", "function", untrustedTool, "{}")));
    });
    when(retrieval.retrieveOnly(List.of(33L), "事务隔离", List.of())).thenAnswer(invocation -> {
      assertThat(Thread.currentThread()).isNotSameAs(request);
      toolParent.set(registry.getCurrentObservation());
      return Observation.createNotStarted("rag.retrieve", registry)
          .observe(InterviewCoachServiceTest::snippets);
    });
    var tracedCoach = new InterviewCoachService(history, knowledge, retrieval, providers,
        JsonMapper.builder().build(), persistence, usage, config, registry);

    var previousSnapshot = new AiCallContext.Snapshot(USER_ID, "request", null, null, null);
    try (var ignored = AiCallContext.withSnapshot(previousSnapshot)) {
      var run = tracedCoach.create(USER_ID, SESSION);
      assertThat(run.traceId()).isEqualTo(traceId);
      assertThat(run.status()).isEqualTo(AgentRunStatus.FAILED);
      assertThat(AiCallContext.snapshot()).isEqualTo(previousSnapshot);
    } finally {
      tracedCoach.shutdown();
    }

    assertThat(stopped).extracting(Observation.Context::getName).containsExactly(
        "gen_ai.test_model", "agent.step", "rag.retrieve", "agent.step",
        "gen_ai.test_model", "agent.step", "agent.step", "agent.run");
    assertThat(stopped.get(0).getParentObservation()).isSameAs(modelParents.get(0));
    assertThat(stopped.get(2).getParentObservation()).isSameAs(toolParent.get());
    assertThat(stopped.get(4).getParentObservation()).isSameAs(modelParents.get(1));
    var runParent = stopped.get(1).getParentObservation();
    assertThat(runParent.getContextView()).isSameAs(stopped.getLast());
    assertThat(stopped.stream().filter(context -> "agent.step".equals(context.getName())))
        .allSatisfy(context -> assertThat(context.getParentObservation()).isSameAs(runParent));
    assertThat(stopped.get(3).getLowCardinalityKeyValue("tool").getValue())
        .isEqualTo(InterviewCoachTools.SEARCH);
    assertThat(stopped.get(6).getLowCardinalityKeyValue("tool").getValue()).isEqualTo("unknown");
    assertThat(stopped.get(6).getError()).isNotNull();
    assertThat(registry.getCurrentObservation()).isNull();
    assertThat(MDC.get("traceId")).isNull();
  }

  @Test
  @DisplayName("真实 ChatClient 按顺序交回两个工具结果，记录模型与检索用量")
  void executesCallbacksManuallyWithRealChatClient() {
    ChatModel model = script();
    when(model.call(any(Prompt.class))).thenAnswer(invocation -> {
      Prompt prompt = invocation.getArgument(0);
      assertThat(AiCallContext.snapshot())
          .extracting(AiCallContext.Snapshot::userId, AiCallContext.Snapshot::agentRunId,
              AiCallContext.Snapshot::scene, AiCallContext.Snapshot::traceId)
          .containsExactly(USER_ID, RUN_ID, "agent", "request-trace");
      var options = (ToolCallingChatOptions) prompt.getOptions();
      assertThat(options.getToolCallbacks()).extracting(tool -> tool.getToolDefinition().name())
          .containsExactly(InterviewCoachTools.REPORT, InterviewCoachTools.SEARCH);
      assertThat(prompt.getSystemMessage().getText()).contains("安全边界");
      assertThat(prompt.getUserMessage().getText()).contains("交易隔离", "weakest", "<data-boundary>");
      var last = prompt.getInstructions().getLast();
      if (last instanceof ToolResponseMessage toolResult) {
        assertThat(toolResult.getResponses()).extracting(ToolResponseMessage.ToolResponse::id)
            .containsExactly("report", "search");
        assertThat(toolResult.getResponses().getFirst().responseData()).contains("overallScore");
        assertThat(toolResult.getResponses().getLast().responseData())
            .contains("教材", "片段内容", "\"kbId\":\"33\"");
        publish(12, 6, "0.005");
        return answer("复习计划引用第 1 题和教材片段 1");
      }
      publish(10, 3, "0.001");
      return toolCalls(
          new ToolCall("report", "function", InterviewCoachTools.REPORT, "{}"),
          new ToolCall("search", "function", InterviewCoachTools.SEARCH,
              """
              {"query":"事务隔离"}
              """));
    });
    when(retrieval.retrieveOnly(List.of(33L), "事务隔离", List.of())).thenAnswer(invocation -> {
      assertThat(AiCallContext.agentRunId()).isEqualTo(RUN_ID);
      publish(4, 2, "0.002");
      return snippets();
    });

    var snapshot = new AiCallContext.Snapshot(USER_ID, "request", null, null, "request-trace");
    try (var ignored = AiCallContext.withSnapshot(snapshot)) {
      var run = coach.create(USER_ID, SESSION);
      assertThat(AiCallContext.snapshot()).isEqualTo(snapshot);
      assertThat(run.status()).isEqualTo(AgentRunStatus.SUCCEEDED);
      assertThat(run.plan()).contains("复习计划");
      assertThat(run.stepCount()).isEqualTo(4);
      assertThat(run.promptTokens()).isEqualTo(26L);
      assertThat(run.completionTokens()).isEqualTo(11L);
      assertThat(run.costCny()).isEqualByComparingTo("0.008");
      assertThat(run.traceId()).isEqualTo("request-trace");
      assertThat(run.steps()).extracting(AgentStepResponse::stepIndex).containsExactly(1, 2, 3, 4);
      assertThat(run.steps()).extracting(AgentStepResponse::stepType)
          .containsExactly(AgentStepType.MODEL, AgentStepType.TOOL,
              AgentStepType.TOOL, AgentStepType.MODEL);
      assertThat(run.steps()).extracting(AgentStepResponse::promptTokens)
          .containsExactly(10L, null, 4L, 12L);
    }
    verify(model, times(2)).call(any(Prompt.class));
    verify(retrieval).retrieveOnly(List.of(33L), "事务隔离", List.of());
    verify(history).getInterviewDetail(SESSION);
    verifyNoInteractions(knowledge);
  }

  @Test
  @DisplayName("普通面试只检索向量化完成的知识库")
  void bindsOnlyCompletedKnowledgeBases() {
    when(history.getInterviewDetail(SESSION)).thenReturn(report(null));
    var kb = mock(KnowledgeBaseEntity.class);
    when(kb.getId()).thenReturn(9L);
    when(knowledge.findByVectorStatusOrderByUploadedAtDesc(VectorStatus.COMPLETED))
        .thenReturn(List.of(kb));
    when(retrieval.retrieveOnly(List.of(9L), "事务隔离", List.of())).thenReturn(snippets());
    when(script().call(any(Prompt.class))).thenReturn(searchCall(), answer("计划"));

    assertThat(coach.create(USER_ID, SESSION).status()).isEqualTo(AgentRunStatus.SUCCEEDED);
    verify(retrieval).retrieveOnly(List.of(9L), "事务隔离", List.of());
    verify(knowledge).findByVectorStatusOrderByUploadedAtDesc(VectorStatus.COMPLETED);
  }

  @Test
  @DisplayName("无知识库且模型直接回答时使用首条消息的报告快照并显示降级")
  void usesInitialSnapshotWithoutToolsOrKnowledge() {
    when(history.getInterviewDetail(SESSION)).thenReturn(report(null));
    when(script().call(any(Prompt.class))).thenAnswer(invocation -> {
      Prompt prompt = invocation.getArgument(0);
      assertThat(prompt.getUserMessage().getText())
          .contains("没有已完成向量化的知识库", "交易隔离", "\"overallScore\":71");
      return answer("复习计划");
    });

    var run = coach.create(USER_ID, SESSION);
    assertThat(run.status()).isEqualTo(AgentRunStatus.SUCCEEDED);
    assertThat(run.plan()).contains(InterviewCoachTools.NO_KNOWLEDGE, "复习计划");
    assertThat(run.promptTokens()).isNull();
    assertThat(run.completionTokens()).isNull();
    assertThat(run.costCny()).isNull();
    verifyNoInteractions(retrieval);
  }

  @Test
  @DisplayName("工具检索失败时仍返回 runId 并保存失败工具步骤")
  void recordsToolFailure() {
    when(script().call(any(Prompt.class))).thenReturn(searchCall());
    when(retrieval.retrieveOnly(anyList(), any(), anyList()))
        .thenThrow(new IllegalStateException("外部调用的原始错误"));

    var run = coach.create(USER_ID, SESSION);
    assertThat(run.id()).isEqualTo(RUN_ID);
    assertThat(run.status()).isEqualTo(AgentRunStatus.FAILED);
    assertThat(run.errorCode()).isEqualTo(7007);
    assertThat(run.error()).contains("工具执行失败").doesNotContain("外部调用的原始错误");
    assertThat(run.steps()).extracting(AgentStepResponse::success).containsExactly(true, false);
    assertThat(run.steps().getLast().name()).isEqualTo(InterviewCoachTools.SEARCH);
    assertThat(run.steps().getLast().error()).isEqualTo(run.error());
  }

  @Test
  @DisplayName("未注册工具产生失败步骤，拒绝调用检索")
  void rejectsUnknownTool() {
    when(script().call(any(Prompt.class))).thenReturn(
        toolCalls(new ToolCall("unexpected", "function", "readOtherSession", "{}")));

    var run = coach.create(USER_ID, SESSION);
    assertThat(run.status()).isEqualTo(AgentRunStatus.FAILED);
    assertThat(run.error()).contains("未注册的工具");
    assertThat(run.steps().getLast().success()).isFalse();
    assertThat(run.steps().getLast().name()).isEqualTo("readOtherSession");
    verifyNoInteractions(retrieval);
  }

  @Test
  @DisplayName("拒绝工具参数中额外的会话和知识库标识")
  void rejectsToolScopeOverrides() {
    when(script().call(any(Prompt.class))).thenReturn(toolCalls(
        new ToolCall("s", "function", InterviewCoachTools.SEARCH,
            """
            {"query":"事务隔离","kbId":999,"sessionId":"other"}
            """)));

    var run = coach.create(USER_ID, SESSION);
    assertThat(run.status()).isEqualTo(AgentRunStatus.FAILED);
    assertThat(run.steps().getLast().error()).contains("工具参数");
    verifyNoInteractions(retrieval);
  }

  @Test
  @DisplayName("模型抛错产生失败模型步骤")
  void recordsModelException() {
    when(script().call(any(Prompt.class))).thenThrow(new IllegalStateException("provider failure"));

    var run = coach.create(USER_ID, SESSION);
    assertThat(run.status()).isEqualTo(AgentRunStatus.FAILED);
    assertThat(run.steps()).singleElement().satisfies(step -> {
      assertThat(step.stepType()).isEqualTo(AgentStepType.MODEL);
      assertThat(step.success()).isFalse();
      assertThat(step.error()).contains("模型调用失败");
    });
  }

  @Test
  @DisplayName("空白最终输出产生失败模型步骤")
  void rejectsEmptyFinalOutput() {
    when(script().call(any(Prompt.class))).thenReturn(answer("  "));

    var run = coach.create(USER_ID, SESSION);
    assertThat(run.plan()).isNull();
    assertThat(run.status()).isEqualTo(AgentRunStatus.FAILED);
    assertThat(run.steps()).singleElement().satisfies(step -> {
      assertThat(step.stepType()).isEqualTo(AgentStepType.MODEL);
      assertThat(step.success()).isFalse();
      assertThat(step.error()).contains("未返回学习计划");
    });
  }

  @Test
  @DisplayName("达到模型轮次上限时终止并保留已完成步骤")
  void enforcesMaxRounds() {
    config.setMaxRounds(2);
    ChatModel model = script();
    when(model.call(any(Prompt.class))).thenReturn(
        toolCalls(new ToolCall("r", "function", InterviewCoachTools.REPORT, "{}")));

    var run = coach.create(USER_ID, SESSION);
    assertThat(run.status()).isEqualTo(AgentRunStatus.FAILED);
    assertThat(run.error()).contains("最大模型轮次");
    assertThat(run.stepCount()).isEqualTo(4);
    assertThat(run.steps()).allMatch(AgentStepResponse::success);
    verify(model, times(2)).call(any(Prompt.class));
  }

  @Test
  @DisplayName("超时取消阻塞检索，晚到的片段和用量无法更新失败轨迹")
  void cancelsBlockingToolAndIgnoresLateCompletion() throws Exception {
    config.setTimeout(Duration.ofSeconds(1));
    var entered = new CountDownLatch(1);
    var interrupted = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    var returned = new CountDownLatch(1);
    ChatModel model = script();
    when(model.call(any(Prompt.class))).thenReturn(searchCall());
    when(retrieval.retrieveOnly(anyList(), any(), anyList())).thenAnswer(invocation -> {
      entered.countDown();
      while (true) {
        try {
          release.await();
          break;
        } catch (InterruptedException e) {
          interrupted.countDown();
        }
      }
      publish(50, 20, "0.005");
      returned.countDown();
      return snippets();
    });

    var request = new FutureTask<>(() -> coach.create(USER_ID, SESSION));
    Thread.ofVirtual().start(request);
    try {
      assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
      var run = request.get(2, TimeUnit.SECONDS);
      assertThat(interrupted.await(2, TimeUnit.SECONDS)).isTrue();
      assertThat(run.status()).isEqualTo(AgentRunStatus.FAILED);
      assertThat(run.error()).contains("超时");
      assertThat(run.steps().getLast().stepType()).isEqualTo(AgentStepType.TOOL);
      assertThat(run.steps().getLast().success()).isFalse();
      assertThat(run.steps().getLast().outputSummary()).isNull();
      release.countDown();
      assertThat(returned.await(2, TimeUnit.SECONDS)).isTrue();

      var stored = persistence.finish(RUN_ID, "晚到的计划", null);
      assertThat(stored).isEqualTo(run);
      assertThat(stored.costCny()).isNull();
      verify(model).call(any(Prompt.class));
      verify(stepRepo, times(2)).save(any(AgentStepEntity.class));
    } finally {
      release.countDown();
    }
  }

  @Test
  @DisplayName("同一截止时间也会取消首轮阻塞的模型调用")
  void cancelsBlockingModel() throws Exception {
    config.setTimeout(Duration.ofSeconds(1));
    var cancelled = new CountDownLatch(1);
    when(script().call(any(Prompt.class))).thenAnswer(invocation -> {
      try {
        new CountDownLatch(1).await();
      } catch (InterruptedException e) {
        cancelled.countDown();
        Thread.currentThread().interrupt();
      }
      return answer("晚到的计划");
    });

    var task = new FutureTask<>(() -> coach.create(USER_ID, SESSION));
    Thread.ofVirtual().start(task);
    try {
      var run = task.get(2, TimeUnit.SECONDS);
      assertThat(cancelled.await(2, TimeUnit.SECONDS)).isTrue();
      assertThat(run.status()).isEqualTo(AgentRunStatus.FAILED);
      assertThat(run.steps()).singleElement().satisfies(step -> {
        assertThat(step.stepType()).isEqualTo(AgentStepType.MODEL);
        assertThat(step.success()).isFalse();
        assertThat(step.error()).contains("超时");
      });
    } finally {
      task.cancel(true);
    }
  }

  @Test
  @DisplayName("混合已知和未知用量时保留未知分项，已知 token 仍计入预算")
  void aggregatesUnknownUsageAndEnforcesKnownBudget() {
    config.setMaxTokens(11);
    ChatModel model = script();
    when(model.call(any(Prompt.class))).thenAnswer(invocation -> {
      publish(8, 2, "0.001");
      return searchCall();
    });
    when(retrieval.retrieveOnly(anyList(), any(), anyList())).thenAnswer(invocation -> {
      publish(null, 1, null);
      return snippets();
    });

    var run = coach.create(USER_ID, SESSION);
    assertThat(run.status()).isEqualTo(AgentRunStatus.FAILED);
    assertThat(run.error()).contains("Token 预算");
    assertThat(run.promptTokens()).isNull();
    assertThat(run.completionTokens()).isEqualTo(3L);
    assertThat(run.costCny()).isNull();
    assertThat(run.steps().getLast().promptTokens()).isNull();
    verify(model).call(any(Prompt.class));
  }

  @Test
  @DisplayName("没有用量事件时使用模型返回的已知 token，并保留未知费用")
  void usesProviderMetadataAsFallback() {
    ChatModel model = script();
    var response = new ChatResponse(List.of(new Generation(new AssistantMessage("OK"))),
        ChatResponseMetadata.builder().usage(new DefaultUsage(9, 3)).build());
    when(model.call(any(Prompt.class))).thenReturn(response);

    var run = coach.create(USER_ID, SESSION);
    assertThat(run.promptTokens()).isEqualTo(9L);
    assertThat(run.completionTokens()).isEqualTo(3L);
    assertThat(run.costCny()).isNull();
  }

  @Test
  @DisplayName("报告内容和步骤摘要均截断，完整学习计划照常返回")
  void boundsReportAndTraceSummaries() {
    var answer = new AnswerDetailDTO(0, "题目".repeat(600), "数据库", "用户作答正文",
        40, "较长反馈".repeat(1000), null, List.of(), null);
    when(history.getInterviewDetail(SESSION)).thenReturn(new InterviewDetailDTO(
        1L, SESSION, 1, "EVALUATED", "COMPLETED", null, 71, "NORMAL", null,
        "总评".repeat(2000), null, null, List.of(), List.of(), List.of(), List.of(),
        List.of(answer)));
    String plan = "学习计划".repeat(500);
    when(script().call(any(Prompt.class))).thenAnswer(invocation -> {
      Prompt prompt = invocation.getArgument(0);
      assertThat(prompt.getUserMessage().getText().length()).isLessThan(2500);
      assertThat(prompt.getUserMessage().getText()).doesNotContain("用户作答正文");
      return answer(plan);
    });

    var run = coach.create(USER_ID, SESSION);
    assertThat(run.plan()).endsWith(plan);
    assertThat(run.steps().getFirst().outputSummary()).hasSize(1024).endsWith("…");
  }

  @Test
  @DisplayName("没有既有评估报告时拒绝复盘，且不创建 run")
  void rejectsSessionWithoutPersistedReport() {
    when(history.getInterviewDetail(SESSION)).thenReturn(new InterviewDetailDTO(
        1L, SESSION, 1, "COMPLETED", "PENDING", null, null, "NORMAL", null, null,
        null, null, List.of(), List.of(), List.of(), List.of(), List.of()));

    assertThatThrownBy(() -> coach.create(USER_ID, SESSION))
        .isInstanceOfSatisfying(BusinessException.class, failure ->
            assertThat(failure.getCode()).isEqualTo(ErrorCode.INTERVIEW_NOT_COMPLETED.getCode()));
    verifyNoInteractions(runRepo, stepRepo, providers, knowledge, retrieval);
  }

  @Test
  @DisplayName("兼容旧版已评估完成且已有评分的 COMPLETED 会话")
  void acceptsLegacyCompletedReport() {
    when(history.getInterviewDetail(SESSION)).thenReturn(new InterviewDetailDTO(
        1L, SESSION, 1, "COMPLETED", "COMPLETED", null, 71, "NORMAL", null,
        "复习事务", null, null, List.of(), List.of(), List.of(), List.of(), List.of()));
    when(script().call(any(Prompt.class))).thenReturn(answer("旧版报告学习计划"));

    var run = coach.create(USER_ID, SESSION);
    assertThat(run.status()).isEqualTo(AgentRunStatus.SUCCEEDED);
    assertThat(run.plan()).contains("旧版报告学习计划");
  }

  private ChatModel script() {
    ChatModel model = mock(ChatModel.class);
    when(model.getOptions()).thenReturn(OpenAiChatOptions.builder().model("scripted").build());
    when(providers.getPlainChatClient()).thenReturn(ChatClient.builder(model).build());
    return model;
  }

  private void publish(Integer input, Integer output, String cost) {
    var context = AiCallContext.snapshot();
    usage.onUsage(new AiUsageEvent(context.userId(), "test", "script", context.scene(),
        input, output, null, cost == null ? null : new BigDecimal(cost), 1, true, null,
        context.traceId(), context.agentRunId(), Instant.now(), context.correlationId()));
  }

  private static ChatResponse answer(String text) {
    return new ChatResponse(List.of(new Generation(new AssistantMessage(text))));
  }

  private static ChatResponse toolCalls(ToolCall... calls) {
    return new ChatResponse(List.of(new Generation(
        AssistantMessage.builder().content("").toolCalls(List.of(calls)).build())));
  }

  private static ChatResponse searchCall() {
    return toolCalls(new ToolCall("s", "function", InterviewCoachTools.SEARCH,
        """
        {"query":"事务隔离"}
        """));
  }

  private static InterviewDetailDTO report(Long knowledgeBaseId) {
    var answer = new AnswerDetailDTO(0, "交易隔离", "数据库", "不保存答案正文",
        40, "缺少幻读说明", null, List.of(), null);
    return new InterviewDetailDTO(1L, SESSION, 1, "EVALUATED", "COMPLETED", null, 71,
        knowledgeBaseId == null ? "NORMAL" : "KNOWLEDGE_BASE", knowledgeBaseId, "复习事务",
        null, null, List.of(), List.of(), List.of(), List.of(), List.of(answer));
  }

  private static RagQueryExecution snippets() {
    return new RagQueryExecution("事务隔离", "事务隔离", List.of(), 5, 0, List.of(
        new RetrievedDoc(1, "片段内容", 0.9, Map.of("kb_id", 33L, "source_name", "教材"))),
        0, 0, 0, null, "RETRIEVED");
  }
}

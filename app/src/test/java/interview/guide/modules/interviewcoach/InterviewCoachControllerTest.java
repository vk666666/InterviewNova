package interview.guide.modules.interviewcoach;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import interview.guide.common.exception.ErrorCode;
import interview.guide.common.exception.GlobalExceptionHandler;
import interview.guide.modules.auth.model.AuthPrincipal;
import interview.guide.modules.interviewcoach.model.AgentRunEntity;
import interview.guide.modules.interviewcoach.model.AgentRunResponse;
import interview.guide.modules.interviewcoach.model.AgentRunStatus;
import interview.guide.modules.interviewcoach.model.AgentStepEntity;
import interview.guide.modules.interviewcoach.model.AgentStepResponse;
import interview.guide.modules.interviewcoach.model.AgentStepType;
import interview.guide.modules.interviewcoach.repository.AgentRunRepository;
import interview.guide.modules.interviewcoach.repository.AgentStepRepository;
import interview.guide.modules.interviewcoach.service.InterviewCoachService;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.json.JsonCompareMode;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class InterviewCoachControllerTest {

  private static final String PATH = "/api/interview-coach/runs";
  private static final String SESSION = "session-1";
  private static final Long RUN_ID = 41L;
  private static final AuthPrincipal OWNER = new AuthPrincipal(7L, "owner");
  private static final AuthPrincipal OTHER = new AuthPrincipal(8L, "other");

  private final InterviewCoachService coach = mock(InterviewCoachService.class);
  private final AgentRunRepository runRepo = mock(AgentRunRepository.class);
  private final AgentStepRepository stepRepo = mock(AgentStepRepository.class);
  private final MockMvc mvc = MockMvcBuilders.standaloneSetup(
      new InterviewCoachController(coach, new AgentRunPersistenceService(runRepo, stepRepo)))
      .setControllerAdvice(new GlobalExceptionHandler()).build();

  @Test
  @DisplayName("POST 以认证用户创建 run，7007、runId 和轨迹保留在成功响应中")
  void returnsFailedRunWithExactContract() throws Exception {
    var now = Instant.parse("2026-12-18T00:00:00Z");
    var step = new AgentStepResponse(1, AgentStepType.MODEL, "interviewCoach",
        "第 1 轮", null, 5, null, null, false, "面试复盘超时", now);
    when(coach.create(OWNER.userId(), SESSION)).thenReturn(new AgentRunResponse(
        RUN_ID, SESSION, AgentRunStatus.FAILED, null, 1, null, null, null,
        7007, "面试复盘超时", null, now, now, List.of(step)));

    mvc.perform(post(PATH).requestAttr(AuthPrincipal.ATTRIBUTE_NAME, OWNER)
            .param("userId", OTHER.userId().toString())
            .contentType(MediaType.APPLICATION_JSON).content("""
                {"sessionId":"session-1"}
                """))
        .andExpect(status().isOk())
        .andExpect(content().json("""
            {
              "code": 200,
              "message": "success",
              "success": true,
              "data": {
                "id": 41,
                "sessionId": "session-1",
                "status": "FAILED",
                "plan": null,
                "stepCount": 1,
                "promptTokens": null,
                "completionTokens": null,
                "costCny": null,
                "errorCode": 7007,
                "error": "面试复盘超时",
                "traceId": null,
                "startedAt": "2026-12-18T00:00:00Z",
                "finishedAt": "2026-12-18T00:00:00Z",
                "steps": [{
                  "stepIndex": 1,
                  "stepType": "MODEL",
                  "name": "interviewCoach",
                  "inputSummary": "第 1 轮",
                  "outputSummary": null,
                  "latencyMs": 5,
                  "promptTokens": null,
                  "completionTokens": null,
                  "success": false,
                  "error": "面试复盘超时",
                  "createdAt": "2026-12-18T00:00:00Z"
                }]
              }
            }
            """, JsonCompareMode.STRICT));
    verify(coach).create(OWNER.userId(), SESSION);
  }

  @Test
  @DisplayName("用户查询他人的 run 固定返回不存在，也不读取步骤")
  void deniesCrossUserRunDetail() throws Exception {
    when(runRepo.findByIdAndUserIdAndKind(RUN_ID, OTHER.userId(), AgentRunEntity.KIND))
        .thenReturn(Optional.empty());

    mvc.perform(get(PATH + "/{runId}", RUN_ID).requestAttr(AuthPrincipal.ATTRIBUTE_NAME, OTHER)
            .param("userId", OWNER.userId().toString()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.code").value(ErrorCode.NOT_FOUND.getCode()));

    verify(runRepo).findByIdAndUserIdAndKind(RUN_ID, OTHER.userId(), AgentRunEntity.KIND);
    verifyNoInteractions(stepRepo);
  }

  @Test
  @DisplayName("按会话查询只返回本人的 run，省略会话时也按用户过滤")
  void scopesBothListQueries() throws Exception {
    String kind = AgentRunEntity.KIND;
    String target = AgentRunEntity.TARGET_TYPE;
    when(runRepo.findByUserIdAndKindAndTargetTypeAndTargetIdOrderByStartedAtDescIdDesc(
        OTHER.userId(), kind, target, SESSION)).thenReturn(List.of());
    when(runRepo.findByUserIdAndKindOrderByStartedAtDescIdDesc(OTHER.userId(), kind))
        .thenReturn(List.of());

    mvc.perform(get(PATH).requestAttr(AuthPrincipal.ATTRIBUTE_NAME, OTHER).param("sessionId", SESSION))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data").isEmpty());
    mvc.perform(get(PATH).requestAttr(AuthPrincipal.ATTRIBUTE_NAME, OTHER))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data").isEmpty());

    verify(runRepo).findByUserIdAndKindAndTargetTypeAndTargetIdOrderByStartedAtDescIdDesc(
        OTHER.userId(), kind, target, SESSION);
    verify(runRepo).findByUserIdAndKindOrderByStartedAtDescIdDesc(OTHER.userId(), kind);
    verifyNoInteractions(stepRepo);
  }

  @Test
  @DisplayName("会话列表一次读取所有 run 的步骤并按 runId 分组")
  void loadsStepsInBulk() throws Exception {
    var first = run(RUN_ID);
    var second = run(42L);
    var step = new AgentStepEntity(42L, new AgentStepResponse(1, AgentStepType.TOOL,
        "getInterviewReport", null, null, 2, null, null, true, null, Instant.now()));
    when(runRepo.findByUserIdAndKindOrderByStartedAtDescIdDesc(OWNER.userId(), AgentRunEntity.KIND))
        .thenReturn(List.of(second, first));
    when(stepRepo.findByRunIdInOrderByRunIdAscStepIndexAsc(List.of(42L, RUN_ID)))
        .thenReturn(List.of(step));

    mvc.perform(get(PATH).requestAttr(AuthPrincipal.ATTRIBUTE_NAME, OWNER))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data[0].id").value(42))
        .andExpect(jsonPath("$.data[0].steps[0].name").value("getInterviewReport"))
        .andExpect(jsonPath("$.data[1].id").value(41))
        .andExpect(jsonPath("$.data[1].steps").isEmpty());

    verify(stepRepo).findByRunIdInOrderByRunIdAscStepIndexAsc(List.of(42L, RUN_ID));
  }

  @Test
  @DisplayName("空白 sessionId 在创建 run 前返回业务错误")
  void rejectsMissingSessionId() throws Exception {
    mvc.perform(post(PATH).requestAttr(AuthPrincipal.ATTRIBUTE_NAME, OWNER)
            .contentType(MediaType.APPLICATION_JSON).content("""
                {"sessionId":""}
                """))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.code").value(ErrorCode.BAD_REQUEST.getCode()));
    verifyNoInteractions(coach, runRepo, stepRepo);
  }

  private static AgentRunEntity run(Long id) {
    var entity = new AgentRunEntity(SESSION, OWNER.userId(), null);
    ReflectionTestUtils.setField(entity, "id", id);
    return entity;
  }
}

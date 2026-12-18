package interview.guide.modules.interviewcoach;

import interview.guide.common.exception.BusinessException;
import interview.guide.common.exception.ErrorCode;
import interview.guide.modules.interviewcoach.model.AgentRunEntity;
import interview.guide.modules.interviewcoach.model.AgentRunResponse;
import interview.guide.modules.interviewcoach.model.AgentRunStatus;
import interview.guide.modules.interviewcoach.model.AgentStepEntity;
import interview.guide.modules.interviewcoach.model.AgentStepResponse;
import interview.guide.modules.interviewcoach.model.AgentStepType;
import interview.guide.modules.interviewcoach.repository.AgentRunRepository;
import interview.guide.modules.interviewcoach.repository.AgentStepRepository;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class AgentRunPersistenceService {

  private final AgentRunRepository runs;
  private final AgentStepRepository steps;

  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public Long start(String sessionId, Long userId, String traceId) {
    return runs.save(new AgentRunEntity(sessionId, userId, traceId)).getId();
  }

  public record StepResult(
      AgentStepType type, String name, String input, String output, long latencyMs,
      Long promptTokens, Long completionTokens, String error
  ) {}

  public record RunUsage(Long promptTokens, Long completionTokens, BigDecimal costCny) {}

  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public void append(Long runId, StepResult result, RunUsage usage) {
    AgentRunEntity run = lock(runId);
    if (run.getStatus() != AgentRunStatus.RUNNING) {
      return;
    }
    int index = run.recordStep(usage.promptTokens(), usage.completionTokens(), usage.costCny());
    var step = new AgentStepResponse(index, result.type(), result.name(), result.input(),
        result.output(), result.latencyMs(), result.promptTokens(), result.completionTokens(),
        result.error() == null, result.error(), Instant.now());
    steps.save(new AgentStepEntity(runId, step));
  }

  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public AgentRunResponse finish(Long runId, String plan, String error) {
    AgentRunEntity run = lock(runId);
    if (run.getStatus() == AgentRunStatus.RUNNING) {
      run.finish(plan, error);
    }
    return run.toResponse(steps.findByRunIdInOrderByRunIdAscStepIndexAsc(List.of(runId))
        .stream().map(AgentStepEntity::toResponse).toList());
  }

  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public AgentRunResponse get(Long userId, Long runId) {
    AgentRunEntity run = runs.findByIdAndUserIdAndKind(runId, userId, AgentRunEntity.KIND)
        .orElseThrow(AgentRunPersistenceService::runNotFound);
    return responses(List.of(run)).getFirst();
  }

  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public List<AgentRunResponse> list(Long userId, String sessionId) {
    List<AgentRunEntity> matches = sessionId == null
        ? runs.findByUserIdAndKindOrderByStartedAtDescIdDesc(userId, AgentRunEntity.KIND)
        : runs.findByUserIdAndKindAndTargetTypeAndTargetIdOrderByStartedAtDescIdDesc(
            userId, AgentRunEntity.KIND, AgentRunEntity.TARGET_TYPE, sessionId);
    return responses(matches);
  }

  private List<AgentRunResponse> responses(List<AgentRunEntity> matches) {
    if (matches.isEmpty()) {
      return List.of();
    }
    var ids = matches.stream().map(AgentRunEntity::getId).toList();
    var byRunId = steps.findByRunIdInOrderByRunIdAscStepIndexAsc(ids).stream()
        .collect(Collectors.groupingBy(AgentStepEntity::getRunId,
            Collectors.mapping(AgentStepEntity::toResponse, Collectors.toUnmodifiableList())));
    return matches.stream()
        .map(run -> run.toResponse(byRunId.getOrDefault(run.getId(), List.of())))
        .toList();
  }

  private AgentRunEntity lock(Long runId) {
    return runs.lockById(runId).orElseThrow(AgentRunPersistenceService::runNotFound);
  }

  private static BusinessException runNotFound() {
    return new BusinessException(ErrorCode.NOT_FOUND, "复盘记录不存在");
  }
}

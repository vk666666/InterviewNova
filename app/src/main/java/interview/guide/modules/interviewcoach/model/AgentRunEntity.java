package interview.guide.modules.interviewcoach.model;

import interview.guide.common.exception.ErrorCode;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

@Entity
@Table(name = "agent_run")
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class AgentRunEntity {

  public static final String KIND = "INTERVIEW_REVIEW";
  public static final String TARGET_TYPE = "INTERVIEW_SESSION";

  @Id
  @GeneratedValue(strategy = GenerationType.IDENTITY)
  @Getter
  private Long id;

  @Column(nullable = false, length = 32)
  private String kind;

  @Column(nullable = false, length = 32)
  private String targetType;

  @Column(nullable = false, length = 36)
  private String targetId;

  @Column(nullable = false)
  private Long userId;

  @Enumerated(EnumType.STRING)
  @Column(nullable = false, length = 16)
  @Getter
  private AgentRunStatus status;

  @Column(columnDefinition = "text")
  private String plan;

  @Column(nullable = false)
  @Getter
  private int stepCount;

  private Long promptTokens;
  private Long completionTokens;

  @Column(precision = 18, scale = 6)
  private BigDecimal costCny;

  @Column(length = 1024)
  private String error;

  @Column(length = 32)
  private String traceId;

  @Column(nullable = false)
  private Instant startedAt;
  private Instant finishedAt;

  public AgentRunEntity(String sessionId, Long userId, String traceId) {
    this.kind = KIND;
    this.targetType = TARGET_TYPE;
    this.targetId = sessionId;
    this.userId = userId;
    this.traceId = traceId;
    this.status = AgentRunStatus.RUNNING;
    this.startedAt = Instant.now();
  }

  public int recordStep(Long promptTokens, Long completionTokens, BigDecimal costCny) {
    this.promptTokens = promptTokens;
    this.completionTokens = completionTokens;
    this.costCny = costCny;
    return ++stepCount;
  }

  public void finish(String plan, String error) {
    this.status = error == null ? AgentRunStatus.SUCCEEDED : AgentRunStatus.FAILED;
    this.plan = plan;
    this.error = error;
    this.finishedAt = Instant.now();
  }

  public AgentRunResponse toResponse(List<AgentStepResponse> steps) {
    Integer errorCode = status == AgentRunStatus.FAILED
        ? ErrorCode.AI_AGENT_RUN_FAILED.getCode() : null;
    return new AgentRunResponse(id, targetId, status, plan, stepCount, promptTokens,
        completionTokens, costCny, errorCode, error, traceId, startedAt, finishedAt, steps);
  }
}

package interview.guide.modules.interviewcoach.model;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import java.time.Instant;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

@Entity
@Table(name = "agent_step", uniqueConstraints =
    @UniqueConstraint(name = "uq_agent_step_run_index", columnNames = {"run_id", "step_index"}))
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class AgentStepEntity {

  @Id
  @GeneratedValue(strategy = GenerationType.IDENTITY)
  private Long id;

  @Column(nullable = false)
  @Getter
  private Long runId;

  @Column(nullable = false)
  private int stepIndex;

  @Enumerated(EnumType.STRING)
  @Column(nullable = false, length = 16)
  private AgentStepType stepType;

  @Column(nullable = false, length = 128)
  private String name;

  @Column(length = 1024)
  private String inputSummary;

  @Column(length = 1024)
  private String outputSummary;

  @Column(nullable = false)
  private long latencyMs;

  private Long promptTokens;
  private Long completionTokens;

  @Column(nullable = false)
  private boolean success;

  @Column(length = 1024)
  private String error;

  @Column(nullable = false)
  private Instant createdAt;

  public AgentStepEntity(Long runId, AgentStepResponse step) {
    this.runId = runId;
    this.stepIndex = step.stepIndex();
    this.stepType = step.stepType();
    this.name = step.name();
    this.inputSummary = step.inputSummary();
    this.outputSummary = step.outputSummary();
    this.latencyMs = step.latencyMs();
    this.promptTokens = step.promptTokens();
    this.completionTokens = step.completionTokens();
    this.success = step.success();
    this.error = step.error();
    this.createdAt = step.createdAt();
  }

  public AgentStepResponse toResponse() {
    return new AgentStepResponse(stepIndex, stepType, name, inputSummary, outputSummary,
        latencyMs, promptTokens, completionTokens, success, error, createdAt);
  }
}

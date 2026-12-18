package interview.guide.modules.interviewcoach.model;

import com.fasterxml.jackson.annotation.JsonFormat;
import com.fasterxml.jackson.annotation.JsonInclude;
import java.time.Instant;

@JsonInclude(JsonInclude.Include.ALWAYS)
public record AgentStepResponse(
    int stepIndex,
    AgentStepType stepType,
    String name,
    String inputSummary,
    String outputSummary,
    long latencyMs,
    Long promptTokens,
    Long completionTokens,
    boolean success,
    String error,
    @JsonFormat(shape = JsonFormat.Shape.STRING) Instant createdAt
) {}

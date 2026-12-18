package interview.guide.modules.interviewcoach.model;

import com.fasterxml.jackson.annotation.JsonFormat;
import com.fasterxml.jackson.annotation.JsonInclude;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

@JsonInclude(JsonInclude.Include.ALWAYS)
public record AgentRunResponse(
    Long id,
    String sessionId,
    AgentRunStatus status,
    String plan,
    int stepCount,
    Long promptTokens,
    Long completionTokens,
    BigDecimal costCny,
    Integer errorCode,
    String error,
    String traceId,
    @JsonFormat(shape = JsonFormat.Shape.STRING) Instant startedAt,
    @JsonFormat(shape = JsonFormat.Shape.STRING) Instant finishedAt,
    List<AgentStepResponse> steps
) {}

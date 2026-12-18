package interview.guide.modules.interviewcoach;

import interview.guide.common.annotation.RateLimit;
import interview.guide.common.result.Result;
import interview.guide.modules.auth.model.AuthPrincipal;
import interview.guide.modules.interviewcoach.model.AgentRunResponse;
import interview.guide.modules.interviewcoach.model.CreateCoachRunRequest;
import interview.guide.modules.interviewcoach.service.InterviewCoachService;
import jakarta.validation.Valid;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/interview-coach/runs")
@RequiredArgsConstructor
public class InterviewCoachController {

  private final InterviewCoachService coach;
  private final AgentRunPersistenceService runs;

  @PostMapping
  @RateLimit(dimension = RateLimit.Dimension.IP, count = 5, timeUnit = RateLimit.TimeUnit.MINUTES)
  public Result<AgentRunResponse> create(
      @RequestAttribute(AuthPrincipal.ATTRIBUTE_NAME) AuthPrincipal principal,
      @Valid @RequestBody CreateCoachRunRequest request) {
    return Result.success(coach.create(principal.userId(), request.sessionId()));
  }

  @GetMapping("/{runId}")
  public Result<AgentRunResponse> get(
      @RequestAttribute(AuthPrincipal.ATTRIBUTE_NAME) AuthPrincipal principal,
      @PathVariable("runId") Long runId) {
    return Result.success(runs.get(principal.userId(), runId));
  }

  @GetMapping
  public Result<List<AgentRunResponse>> list(
      @RequestAttribute(AuthPrincipal.ATTRIBUTE_NAME) AuthPrincipal principal,
      @RequestParam(name = "sessionId", required = false) String sessionId) {
    return Result.success(runs.list(principal.userId(), sessionId));
  }
}

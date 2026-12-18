package interview.guide.modules.interviewcoach.model;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

public record CreateCoachRunRequest(@NotBlank @Size(max = 36) String sessionId) {}

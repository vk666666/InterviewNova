export interface CreateCoachRunRequest {
  sessionId: string;
}

export type CoachRunStatus = 'RUNNING' | 'SUCCEEDED' | 'FAILED';

export interface AgentStepResponse {
  stepIndex: number;
  stepType: 'MODEL' | 'TOOL';
  name: string;
  inputSummary: string | null;
  outputSummary: string | null;
  latencyMs: number;
  promptTokens: number | null;
  completionTokens: number | null;
  success: boolean;
  error: string | null;
  createdAt: string;
}

export interface CoachRunResponse {
  id: number;
  sessionId: string;
  status: CoachRunStatus;
  plan: string | null;
  stepCount: number;
  promptTokens: number | null;
  completionTokens: number | null;
  costCny: number | null;
  error: string | null;
  errorCode?: number | null;
  traceId: string | null;
  startedAt: string;
  finishedAt: string | null;
  steps: AgentStepResponse[];
}

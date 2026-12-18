import { request } from './request';
import type { CoachRunResponse, CreateCoachRunRequest } from '../types/interviewCoach';

const runsPath = '/api/interview-coach/runs';

export const interviewCoachApi = {
  createRun(body: CreateCoachRunRequest): Promise<CoachRunResponse> {
    return request.post<CoachRunResponse>(runsPath, body, { timeout: 150000 });
  },

  getRun(runId: number, signal?: AbortSignal): Promise<CoachRunResponse> {
    return request.get<CoachRunResponse>(`${runsPath}/${runId}`, { signal });
  },

  listRuns(sessionId?: string, signal?: AbortSignal): Promise<CoachRunResponse[]> {
    return request.get<CoachRunResponse[]>(runsPath, { params: { sessionId }, signal });
  },
};

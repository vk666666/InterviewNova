import { request } from './request';
import type { AiUsageSummary } from '../types/aiUsage';

export const aiUsageApi = {
  summary: (from?: string, to?: string) => request.get<AiUsageSummary>(
    '/api/ai-usage/me/summary', { params: { from, to } },
  ),
};

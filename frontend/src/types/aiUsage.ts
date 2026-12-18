export interface AiDailyUsage {
  date: string;
  calls: number;
  failedCalls: number;
  promptTokens: number | null;
  completionTokens: number | null;
  totalTokens: number | null;
  costCny: number | null;
  missingUsageCalls: number;
  unpricedCalls: number;
}

export interface AiUsageQuota {
  enabled: boolean;
  dailyTokensPerUser: number | null;
  dailyCostCnyPerUser: number | null;
  usedTokensToday: number | null;
  usedCostCnyToday: number | null;
  remainingTokensToday: number | null;
  remainingCostCnyToday: number | null;
}

export interface AiUsageSummary {
  enabled: boolean;
  from: string;
  to: string;
  daily: AiDailyUsage[];
  quota: AiUsageQuota;
}

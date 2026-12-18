import { useCallback, useEffect, useRef, useState } from 'react';
import { BarChart3, Loader2, RefreshCw } from 'lucide-react';
import { aiUsageApi } from '../api/aiUsage';
import type { AiDailyUsage, AiUsageSummary } from '../types/aiUsage';

const numberText = (value: number | null) => value === null ? '未知' : value.toLocaleString('zh-CN');
const costText = (value: number | null) => value === null ? '未知' : `¥${value.toFixed(6)}`;

function sumKnown(rows: AiDailyUsage[], field: 'totalTokens' | 'costCny'): number | null {
  return rows.some(row => row[field] === null)
    ? null : rows.reduce((sum, row) => sum + (row[field] ?? 0), 0);
}

export default function AiUsageCard() {
  const [summary, setSummary] = useState<AiUsageSummary | null>(null);
  const [range, setRange] = useState<'today' | 'week'>('today');
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState('');
  const version = useRef(0);

  const load = useCallback(async () => {
    const current = ++version.current;
    setLoading(true);
    setError('');
    try {
      const result = await aiUsageApi.summary();
      if (version.current === current) setSummary(result);
    } catch (cause) {
      if (version.current === current) {
        setError(cause instanceof Error ? cause.message : '加载 AI 用量失败');
      }
    } finally {
      if (version.current === current) setLoading(false);
    }
  }, []);

  useEffect(() => {
    void load();
    return () => { version.current++; };
  }, [load]);

  const rows = summary?.daily.filter(row => range === 'week' || row.date === summary.to) ?? [];
  const calls = rows.reduce((sum, row) => sum + row.calls, 0);
  const failures = rows.reduce((sum, row) => sum + row.failedCalls, 0);
  const incomplete = rows.some(row => row.missingUsageCalls > 0 || row.unpricedCalls > 0);
  const quota = summary?.quota;
  const progress = quota?.enabled && quota.usedTokensToday !== null && quota.dailyTokensPerUser !== null
    ? quota.dailyTokensPerUser > 0
      ? Math.min(100, quota.usedTokensToday / quota.dailyTokensPerUser * 100) : 100
    : null;

  return (
    <section aria-label="AI 用量" aria-busy={loading}
      className="mb-8 rounded-xl border border-slate-200 bg-white p-5 shadow-sm dark:border-slate-700 dark:bg-slate-800">
      <div className="mb-5 flex flex-wrap items-center justify-between gap-3">
        <h2 className="flex items-center gap-2 text-base font-semibold text-slate-800 dark:text-white">
          <BarChart3 className="h-5 w-5 text-primary-500" />AI 用量
        </h2>
        <div className="flex items-center gap-2">
          {(['today', 'week'] as const).map(value => (
            <button key={value} type="button" aria-pressed={range === value} onClick={() => setRange(value)}
              className={`rounded-lg px-3 py-1.5 text-xs font-medium transition-colors ${range === value
                ? 'bg-primary-50 text-primary-700 dark:bg-primary-900/30 dark:text-primary-300'
                : 'text-slate-500 hover:bg-slate-100 dark:hover:bg-slate-700'}`}>
              {value === 'today' ? '今日' : '近 7 天'}
            </button>
          ))}
          <button type="button" aria-label="刷新 AI 用量" disabled={loading} onClick={() => void load()}
            className="rounded-lg p-2 text-slate-500 hover:bg-slate-100 disabled:opacity-50 dark:hover:bg-slate-700">
            <RefreshCw className={`h-4 w-4 ${loading ? 'animate-spin' : ''}`} />
          </button>
        </div>
      </div>
      {loading ? (
        <p role="status" className="flex items-center gap-2 py-6 text-sm text-slate-500">
          <Loader2 className="h-4 w-4 animate-spin" />正在加载用量…
        </p>
      ) : error ? (
        <div role="alert" className="flex items-center justify-between gap-3 text-sm text-red-600 dark:text-red-400">
          <span>{error}</span><button type="button" className="shrink-0 underline" onClick={() => void load()}>重试</button>
        </div>
      ) : summary && !summary.enabled ? (
        <p className="py-4 text-sm text-slate-500">用量统计已关闭</p>
      ) : summary ? (
        <>
          <div className="grid grid-cols-3 gap-3 rounded-lg bg-slate-50 p-4 dark:bg-slate-900/30">
            {[
              ['调用次数', numberText(calls)], ['Token', numberText(sumKnown(rows, 'totalTokens'))],
              ['费用', costText(sumKnown(rows, 'costCny'))],
            ].map(([label, value]) => (
              <div key={label} className="min-w-0">
                <p className="mb-1 text-xs text-slate-500 dark:text-slate-400">{label}</p>
                <p className="break-all text-lg font-semibold tabular-nums text-slate-800 dark:text-white">{value}</p>
              </div>
            ))}
          </div>
          <p className="mt-2 text-xs text-slate-500">
            {range === 'today' ? summary.to : `${summary.from} 至 ${summary.to}`} · 失败 {failures} 次
          </p>
          {incomplete && <p className="mt-2 text-xs text-amber-700 dark:text-amber-400">部分调用的用量或费用未知，相关汇总显示为未知。</p>}
          {quota?.enabled ? (
            <div className="mt-4 border-t border-slate-100 pt-4 text-sm dark:border-slate-700">
              <p className="text-slate-600 dark:text-slate-300">
                今日剩余 Token：{quota.dailyTokensPerUser === null ? '不限额' : numberText(quota.remainingTokensToday)}
              </p>
              {progress !== null && <div role="progressbar" aria-label="今日 Token 配额使用比例"
                aria-valuenow={Math.round(progress)} aria-valuemin={0} aria-valuemax={100}
                className="mt-2 h-1.5 overflow-hidden rounded-full bg-slate-100 dark:bg-slate-700">
                <div className="h-full rounded-full bg-primary-500" style={{ width: `${progress}%` }} />
              </div>}
              <p className="mt-2 text-xs text-slate-500">
                今日费用余量：{quota.dailyCostCnyPerUser === null ? '未设置费用配额' : costText(quota.remainingCostCnyToday)}
              </p>
            </div>
          ) : <p className="mt-4 text-xs text-slate-500">配额未启用</p>}
          {range === 'week' && <div className="mt-4 overflow-x-auto">
            <table className="w-full text-right text-xs tabular-nums text-slate-600 dark:text-slate-300">
              <thead><tr className="border-b border-slate-100 text-slate-500 dark:border-slate-700">
                <th className="py-2 text-left font-medium">日期</th><th className="font-medium">调用</th>
                <th className="font-medium">Token</th><th className="font-medium">费用</th>
              </tr></thead>
              <tbody>{rows.map(row => <tr key={row.date} className="border-b border-slate-100 last:border-0 dark:border-slate-700">
                <td className="py-2 text-left">{row.date}</td><td>{row.calls}</td>
                <td>{numberText(row.totalTokens)}</td><td>{costText(row.costCny)}</td>
              </tr>)}</tbody>
            </table>
          </div>}
        </>
      ) : null}
    </section>
  );
}

import { useEffect, useRef, useState } from 'react';
import { CheckCircle2, CircleAlert, ClipboardList, Loader2, RefreshCw, Sparkles } from 'lucide-react';
import ReactMarkdown from 'react-markdown';
import { useSearchParams } from 'react-router-dom';
import remarkGfm from 'remark-gfm';
import { interviewApi, type TextSessionMeta } from '../api/interview';
import { interviewCoachApi } from '../api/interviewCoach';
import { getErrorMessage } from '../api/request';
import type { AgentStepResponse, CoachRunResponse, CoachRunStatus } from '../types/interviewCoach';
import { hasEvaluatedInterviewReport } from './interviewHistoryStats';
import MarkdownExportButton from '../components/MarkdownExportButton';
import { buildCoachPlanMarkdown, markdownFilename } from '../utils/markdownExport';

const statusLabels: Record<CoachRunStatus, string> = {
  RUNNING: '生成中',
  SUCCEEDED: '已生成',
  FAILED: '生成失败',
};

const panelClass = 'min-w-0 rounded-2xl border border-slate-200 bg-white p-5 shadow-sm dark:border-slate-700 dark:bg-slate-900';
const retryClass = 'inline-flex items-center gap-1.5 rounded-lg px-2 py-1 text-sm font-medium text-primary-600 hover:bg-primary-50 disabled:opacity-50 dark:text-primary-400 dark:hover:bg-slate-800';
const dateFormat = new Intl.DateTimeFormat('zh-CN', { dateStyle: 'medium', timeStyle: 'short' });

interface GenerationState {
  pending: boolean;
  error: string | null;
  runs: CoachRunResponse[];
}

const initialGeneration: GenerationState = { pending: false, error: null, runs: [] };

function formatTime(value: string): string {
  return dateFormat.format(new Date(value));
}

function formatTokens(value: number | null): string {
  return value == null ? '未知' : value.toLocaleString('zh-CN');
}

function StepTimeline({ steps }: { steps: AgentStepResponse[] }) {
  return (
    <section aria-labelledby="coach-steps">
      <h3 id="coach-steps" className="mb-3 font-semibold">步骤时间线</h3>
      {steps.length === 0 ? (
        <p className="text-sm text-slate-500 dark:text-slate-400">暂无步骤记录</p>
      ) : (
        <ol className="ml-2 space-y-4 border-l border-slate-200 pl-5 dark:border-slate-700">
          {[...steps].sort((first, second) => first.stepIndex - second.stepIndex).map(step => (
            <li key={step.stepIndex} className="relative text-sm">
              {step.success
                ? <CheckCircle2 className="absolute -left-7 top-0.5 h-4 w-4 bg-white text-emerald-600 dark:bg-slate-900" aria-hidden="true" />
                : <CircleAlert className="absolute -left-7 top-0.5 h-4 w-4 bg-white text-red-600 dark:bg-slate-900" aria-hidden="true" />}
              <div className="flex flex-wrap items-baseline gap-x-3 gap-y-1">
                <span className="font-medium">步骤 {step.stepIndex} · {step.stepType === 'MODEL' ? '模型' : '工具'}</span>
                <span className="break-all font-mono text-xs">{step.name}</span>
                <span className={step.success ? 'text-emerald-700 dark:text-emerald-400' : 'text-red-700 dark:text-red-400'}>
                  {step.success ? '成功' : '失败'}
                </span>
              </div>
              <p className="mt-1 text-xs text-slate-500 dark:text-slate-400">
                {step.latencyMs.toLocaleString('zh-CN')} ms · 输入 tokens {formatTokens(step.promptTokens)} · 输出 tokens {formatTokens(step.completionTokens)}
              </p>
              <dl className="mt-2 space-y-1 whitespace-pre-wrap break-words text-slate-600 dark:text-slate-300">
                {step.inputSummary && <div><dt className="mr-2 inline font-medium">输入</dt><dd className="inline">{step.inputSummary}</dd></div>}
                {step.outputSummary && <div><dt className="mr-2 inline font-medium">输出</dt><dd className="inline">{step.outputSummary}</dd></div>}
                {step.error && <div className="text-red-700 dark:text-red-400"><dt className="mr-2 inline font-medium">错误</dt><dd className="inline">{step.error}</dd></div>}
              </dl>
              <time className="mt-1 block text-xs text-slate-500 dark:text-slate-400" dateTime={step.createdAt}>
                {formatTime(step.createdAt)}
              </time>
            </li>
          ))}
        </ol>
      )}
    </section>
  );
}

function RunDetail({ run }: { run: CoachRunResponse }) {
  return (
    <section aria-labelledby="coach-run-detail" className={`${panelClass} space-y-5 text-slate-900 dark:text-slate-100`}>
      <div>
        <h2 id="coach-run-detail" className="text-lg font-semibold">运行 #{run.id} · {statusLabels[run.status]}</h2>
        <p className="mt-1 text-sm text-slate-500 dark:text-slate-400">
          开始于 {formatTime(run.startedAt)}{run.finishedAt && ` · 结束于 ${formatTime(run.finishedAt)}`}
        </p>
        <p className="mt-1 text-sm text-slate-500 dark:text-slate-400">
          {run.stepCount} 个步骤 · 输入 tokens {formatTokens(run.promptTokens)} · 输出 tokens {formatTokens(run.completionTokens)}
          {' · 成本 '}{run.costCny == null ? '未知' : `¥${run.costCny}`}
        </p>
        {run.traceId && <p className="mt-1 break-all text-xs text-slate-500 dark:text-slate-400">Trace ID {run.traceId}</p>}
      </div>
      {run.status === 'FAILED' && (
        <div role="alert" className="break-words rounded-lg bg-red-50 p-3 text-sm text-red-700 dark:bg-red-950/40 dark:text-red-300">
          <p className="font-medium">学习计划生成失败 · Run ID {run.id}{run.errorCode != null && ` · 错误码 ${run.errorCode}`}</p>
          <p className="mt-1">{run.error || '服务端未提供错误详情'}</p>
        </div>
      )}
      {run.status === 'SUCCEEDED' && run.plan?.trim() && (
        <section aria-labelledby="coach-plan">
          <h3 id="coach-plan" className="mb-3 font-semibold">学习计划</h3>
          <div className="prose prose-slate prose-sm max-w-none break-words dark:prose-invert">
            <ReactMarkdown remarkPlugins={[remarkGfm]}>{run.plan}</ReactMarkdown>
          </div>
          <div className="mt-4 flex justify-end">
            <MarkdownExportButton
              filename={markdownFilename('复习计划', `${run.sessionId}-${run.id}`)}
              label="导出学习计划 Markdown"
              getContent={() => buildCoachPlanMarkdown(run)}
            />
          </div>
        </section>
      )}
      <StepTimeline steps={run.steps} />
    </section>
  );
}

function SessionRuns({ sessionId, generation, onGenerate }: {
  sessionId: string;
  generation: GenerationState;
  onGenerate: () => void;
}) {
  const [runs, setRuns] = useState<CoachRunResponse[]>([]);
  const [historyError, setHistoryError] = useState<string | null>(null);
  const [loading, setLoading] = useState(true);
  const [historyVersion, setHistoryVersion] = useState(0);
  const [selectedRunId, setSelectedRunId] = useState<number | null>(null);

  useEffect(() => {
    const controller = new AbortController();
    interviewCoachApi.listRuns(sessionId, controller.signal)
      .then(data => {
        if (!controller.signal.aborted) setRuns(data);
      })
      .catch(error => {
        if (!controller.signal.aborted) setHistoryError(getErrorMessage(error));
      })
      .finally(() => {
        if (!controller.signal.aborted) setLoading(false);
      });
    return () => controller.abort();
  }, [sessionId, historyVersion]);

  const refreshHistory = () => {
    setLoading(true);
    setHistoryError(null);
    setHistoryVersion(version => version + 1);
  };

  const runsById = new Map(generation.runs.map(run => [run.id, run]));
  for (const run of runs) {
    if (run.status !== 'RUNNING' || !runsById.has(run.id)) runsById.set(run.id, run);
  }
  const history = [...runsById.values()].sort((first, second) =>
    new Date(second.startedAt).getTime() - new Date(first.startedAt).getTime() || second.id - first.id,
  );
  const selectedRun = (selectedRunId === null ? undefined : runsById.get(selectedRunId)) ?? history[0];

  return (
    <>
      <div className="flex flex-wrap items-center gap-3">
        <button
          type="button"
          onClick={() => { setSelectedRunId(null); onGenerate(); }}
          disabled={generation.pending}
          className="inline-flex items-center gap-2 rounded-lg bg-primary-600 px-4 py-2.5 text-sm font-semibold text-white hover:bg-primary-700 disabled:opacity-60"
        >
          {generation.pending ? <Loader2 className="h-4 w-4 animate-spin" aria-hidden="true" /> : <Sparkles className="h-4 w-4" aria-hidden="true" />}
          {generation.pending ? '正在生成学习计划…' : '生成学习计划'}
        </button>
        {generation.pending && <p role="status" className="text-sm text-slate-500 dark:text-slate-400">正在复盘本场面试，请稍候。</p>}
      </div>
      {generation.error && <p role="alert" className="text-sm text-red-700 dark:text-red-400">生成请求失败 · {generation.error}</p>}

      <div className="grid items-start gap-5 xl:grid-cols-[minmax(0,1fr)_minmax(0,2fr)]">
        <section aria-labelledby="coach-history" className={panelClass}>
          <div className="mb-3 flex flex-wrap items-center justify-between gap-2">
            <h2 id="coach-history" className="font-semibold">历史运行</h2>
            <button type="button" onClick={refreshHistory} disabled={loading} className={retryClass}>
              <RefreshCw className="h-3.5 w-3.5" aria-hidden="true" /> {historyError ? '重试加载历史' : '刷新历史'}
            </button>
          </div>
          {loading && <p role="status" className="text-sm text-slate-500 dark:text-slate-400">正在加载历史运行…</p>}
          {historyError && <p role="alert" className="text-sm text-red-700 dark:text-red-400">加载历史运行失败 · {historyError}</p>}
          {!loading && !historyError && history.length === 0 && (
            <p className="text-sm text-slate-500 dark:text-slate-400">本场面试暂无运行记录</p>
          )}
          <ul className="space-y-2">
            {history.map(run => (
              <li key={run.id}>
                <button
                  type="button"
                  aria-pressed={run.id === selectedRun?.id}
                  onClick={() => setSelectedRunId(run.id)}
                  className="block w-full rounded-lg border border-slate-200 px-3 py-2 text-left text-sm hover:bg-slate-50 aria-pressed:border-primary-500 aria-pressed:bg-primary-50 dark:border-slate-700 dark:hover:bg-slate-800 dark:aria-pressed:bg-primary-900/30"
                >
                  <span className="block font-medium">运行 #{run.id} · {statusLabels[run.status]}</span>
                  <time className="text-xs text-slate-500 dark:text-slate-400" dateTime={run.startedAt}>{formatTime(run.startedAt)}</time>
                </button>
              </li>
            ))}
          </ul>
        </section>
        {selectedRun && <RunDetail run={selectedRun} />}
      </div>
    </>
  );
}

export default function InterviewCoachPage() {
  const [searchParams, setSearchParams] = useSearchParams();
  const [sessions, setSessions] = useState<TextSessionMeta[]>([]);
  const [sessionError, setSessionError] = useState<string | null>(null);
  const [loadingSessions, setLoadingSessions] = useState(true);
  const [sessionVersion, setSessionVersion] = useState(0);
  const [generations, setGenerations] = useState(new Map<string, GenerationState>());
  const pendingSessions = useRef(new Set<string>());

  useEffect(() => {
    let active = true;
    interviewApi.listSessions()
      .then(data => {
        if (active) setSessions(data.filter(hasEvaluatedInterviewReport));
      })
      .catch(error => {
        if (active) setSessionError(getErrorMessage(error));
      })
      .finally(() => {
        if (active) setLoadingSessions(false);
      });
    return () => { active = false; };
  }, [sessionVersion]);

  const requestedSessionId = searchParams.get('sessionId');
  const selectedSession = sessions.find(session => session.sessionId === requestedSessionId);
  const sessionNotice = requestedSessionId
    ? '指定的面试会话不可用或尚无评估报告。'
    : sessions.length === 0 ? '暂无已有评估报告的文字面试。' : null;

  const selectSession = (sessionId: string) => {
    const params = new URLSearchParams(searchParams);
    if (sessionId) params.set('sessionId', sessionId);
    else params.delete('sessionId');
    setSearchParams(params);
  };

  const retrySessions = () => {
    setLoadingSessions(true);
    setSessionError(null);
    setSessionVersion(version => version + 1);
  };

  const updateGeneration = (sessionId: string, update: (previous: GenerationState) => GenerationState) => {
    setGenerations(previous => new Map(previous).set(sessionId, update(previous.get(sessionId) ?? initialGeneration)));
  };

  const generate = async (sessionId: string) => {
    if (pendingSessions.current.has(sessionId)) return;
    pendingSessions.current.add(sessionId);
    updateGeneration(sessionId, previous => ({ ...previous, pending: true, error: null }));
    try {
      const run = await interviewCoachApi.createRun({ sessionId });
      updateGeneration(sessionId, previous => ({ ...previous, pending: false, runs: [run, ...previous.runs] }));
    } catch (error) {
      updateGeneration(sessionId, previous => ({ ...previous, pending: false, error: getErrorMessage(error) }));
    } finally {
      pendingSessions.current.delete(sessionId);
    }
  };

  return (
    <div className="mx-auto max-w-6xl space-y-5 text-slate-900 dark:text-slate-100">
      <h1 className="flex items-center gap-3 text-2xl font-bold">
        <ClipboardList className="h-6 w-6 text-primary-600 dark:text-primary-400" aria-hidden="true" /> 面试复盘
      </h1>
      <section className={panelClass} aria-labelledby="coach-session-label">
        <label id="coach-session-label" htmlFor="coach-session" className="block text-sm font-medium">文字面试会话</label>
        <select
          id="coach-session"
          className="mt-2 w-full max-w-xl rounded-lg border border-slate-300 bg-white px-3 py-2 text-sm disabled:opacity-60 dark:border-slate-700 dark:bg-slate-800"
          value={selectedSession?.sessionId ?? ''}
          onChange={event => selectSession(event.target.value)}
          disabled={loadingSessions || sessions.length === 0}
        >
          <option value="">选择一场已有评估报告的面试</option>
          {sessions.map(session => (
            <option key={session.sessionId} value={session.sessionId}>
              {session.sourceType === 'KNOWLEDGE_BASE' ? '知识库面试' : '模拟面试'} #{session.sessionId.slice(-8)}
              {' · '}{formatTime(session.completedAt ?? session.createdAt)}{' · '}{session.overallScore} 分
            </option>
          ))}
        </select>
        {loadingSessions && <p role="status" className="mt-2 text-sm text-slate-500 dark:text-slate-400">正在加载面试会话…</p>}
        {sessionError && (
          <div className="mt-2 flex flex-wrap items-center gap-2">
            <p role="alert" className="text-sm text-red-700 dark:text-red-400">加载面试会话失败 · {sessionError}</p>
            <button type="button" onClick={retrySessions} className={retryClass}>
              <RefreshCw className="h-3.5 w-3.5" aria-hidden="true" /> 重试加载会话
            </button>
          </div>
        )}
        {!loadingSessions && !sessionError && !selectedSession && sessionNotice && (
          <p className="mt-2 text-sm text-slate-500 dark:text-slate-400">{sessionNotice}</p>
        )}
      </section>
      {selectedSession && (
        <SessionRuns
          key={selectedSession.sessionId}
          sessionId={selectedSession.sessionId}
          generation={generations.get(selectedSession.sessionId) ?? initialGeneration}
          onGenerate={() => void generate(selectedSession.sessionId)}
        />
      )}
    </div>
  );
}

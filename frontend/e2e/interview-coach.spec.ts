import { expect, test, type Page } from '@playwright/test';
import type { TextSessionMeta } from '../src/api/interview';
import type { AgentStepResponse, CoachRunResponse } from '../src/types/interviewCoach';

const runsPath = '/api/interview-coach/runs';
const time = '2026-12-17T08:00:00Z';
const completedSession = 'coach-evaluated';
const legacySession = 'coach-legacy';
const unscoredSession = 'coach-unscored';

function session(sessionId: string, overrides: Partial<TextSessionMeta> = {}): TextSessionMeta {
  return {
    sessionId, skillId: 'java', difficulty: 'MEDIUM', resumeId: null, totalQuestions: 1,
    status: 'EVALUATED', evaluateStatus: 'COMPLETED', evaluateError: null, overallScore: 72,
    sourceType: 'NORMAL', knowledgeBaseId: null, createdAt: time, completedAt: time,
    ...overrides,
  };
}

function step(stepIndex: number, overrides: Partial<AgentStepResponse> = {}): AgentStepResponse {
  return {
    stepIndex, stepType: 'MODEL', name: 'coach-model', inputSummary: null, outputSummary: null,
    latencyMs: 42, promptTokens: 100, completionTokens: 20, success: true, error: null,
    createdAt: time, ...overrides,
  };
}

function run(id: number, sessionId: string, overrides: Partial<CoachRunResponse> = {}): CoachRunResponse {
  return {
    id, sessionId, status: 'SUCCEEDED', plan: '## 本周复习\n\n- 练习线程池拒绝策略', stepCount: 0,
    promptTokens: 200, completionTokens: 40, costCny: 0.002, error: null, traceId: 'test-trace',
    startedAt: time, finishedAt: time, steps: [], ...overrides,
  };
}

function deferred() {
  let resolve!: () => void;
  const promise = new Promise<void>(done => { resolve = done; });
  return { promise, resolve };
}

async function mockCoach(page: Page, options: {
  history: (sessionId: string) => CoachRunResponse[] | Promise<CoachRunResponse[]>;
  generate: (sessionId: string) => CoachRunResponse | Promise<CoachRunResponse>;
}) {
  await page.addInitScript(() => {
    const payload = btoa('1|coach-test|4102444800').replace(/=+$/, '');
    localStorage.setItem('auth_token', `${payload}.test-signature`);
    localStorage.setItem('auth_user', JSON.stringify({ username: 'coach-test', displayName: '复盘测试' }));
  });
  const sessions = [
    session(completedSession, { evaluateStatus: 'PROCESSING' }),
    session(legacySession, { status: 'COMPLETED', overallScore: 0 }),
    session(unscoredSession, { status: 'COMPLETED', evaluateStatus: 'PROCESSING', overallScore: null }),
    session('coach-missing-report', { overallScore: null }),
  ];
  await page.route(url => url.pathname.startsWith('/api/'), async route => {
    const url = new URL(route.request().url());
    const detail = sessions.find(item => url.pathname === `/api/interview/sessions/${item.sessionId}/details`);
    let data: unknown;
    if (url.pathname === '/api/interview/sessions') {
      data = sessions;
    } else if (detail) {
      data = { ...detail, id: 1, overallFeedback: '已有面试报告', answers: [] };
    } else if (url.pathname === runsPath && route.request().method() === 'GET') {
      try {
        data = await options.history(url.searchParams.get('sessionId') ?? '');
      } catch (error) {
        await route.fulfill({ json: { code: 500, message: (error as Error).message, data: null } });
        return;
      }
    } else if (url.pathname === runsPath && route.request().method() === 'POST') {
      const body = route.request().postDataJSON() as { sessionId: string };
      expect(body).toEqual({ sessionId: body.sessionId });
      data = await options.generate(body.sessionId);
    } else {
      await route.fulfill({ status: 404, json: { code: 404, message: '未处理的测试接口', data: null } });
      return;
    }
    await route.fulfill({ json: { code: 200, message: 'success', data } });
  });
}

test('评分详情入口预选会话，同步生成 Markdown 计划并按顺序展示多步轨迹', async ({ page }) => {
  const releaseGeneration = deferred();
  await mockCoach(page, {
    history: () => [],
    generate: async sessionId => {
      expect(sessionId).toBe(completedSession);
      await releaseGeneration.promise;
      return run(101, sessionId, {
        stepCount: 4,
        steps: [
          step(3, { stepType: 'TOOL', name: 'searchKnowledgeBase', outputSummary: '命中线程池笔记' }),
          step(1),
          step(4),
          step(2, { stepType: 'TOOL', name: 'getInterviewReport' }),
        ],
      });
    },
  });

  const unscoredDetail = page.waitForResponse(response =>
    new URL(response.url()).pathname === `/api/interview/sessions/${unscoredSession}/details`,
  );
  await page.goto(`/interviews/${unscoredSession}`);
  await unscoredDetail;
  await expect(page.getByRole('heading', { name: /面试详情/ })).toBeVisible({ timeout: 15_000 });
  await expect(page.getByRole('main').getByText('已有面试报告', { exact: true })).toBeVisible();
  await expect(page.getByRole('main').getByRole('link', { name: '生成学习计划' })).toHaveCount(0);
  await page.goto(`/interviews/${completedSession}`);
  await page.getByRole('main').getByRole('link', { name: '生成学习计划' }).click();
  await expect(page).toHaveURL(`/coach?sessionId=${completedSession}`);
  const selector = page.getByRole('combobox', { name: '文字面试会话' });
  await expect(selector).toHaveValue(completedSession);
  await expect(selector.locator('option')).toHaveCount(3);
  await expect(selector.locator(`option[value="${unscoredSession}"]`)).toHaveCount(0);
  await expect(selector.locator(`option[value="${legacySession}"]`)).toContainText('0 分');

  try {
    await page.getByRole('button', { name: '生成学习计划', exact: true }).click();
    await expect(page.getByRole('button', { name: '正在生成学习计划…' })).toBeDisabled();
  } finally {
    releaseGeneration.resolve();
  }
  await expect(page.getByRole('heading', { name: '本周复习' })).toBeVisible();
  await expect(page.getByRole('region', { name: '学习计划' }).getByRole('listitem')).toHaveText('练习线程池拒绝策略');
  const steps = page.getByRole('region', { name: '步骤时间线' }).getByRole('listitem');
  await expect(steps).toHaveCount(4);
  await expect(steps.nth(0)).toContainText('步骤 1 · 模型');
  await expect(steps.nth(1)).toContainText('getInterviewReport');
  await expect(steps.nth(2)).toContainText('searchKnowledgeBase');
  await expect(steps.nth(3)).toContainText('步骤 4 · 模型');
  await expect(page.getByRole('region', { name: '历史运行' }).getByRole('button', { name: /运行 #101 · 已生成/ })).toBeVisible();
});

test('历史加载可重试，成功响应中的失败 run 展示错误、编号和已保存步骤', async ({ page }) => {
  let loadFailed = true;
  let savedRun: CoachRunResponse | undefined;
  await mockCoach(page, {
    history: () => {
      if (loadFailed) throw new Error('历史服务暂不可用');
      return savedRun ? [savedRun, run(199, completedSession)] : [run(199, completedSession)];
    },
    generate: sessionId => {
      savedRun = run(200, sessionId, {
        status: 'FAILED', error: '知识库工具执行失败', errorCode: 7007, plan: null, stepCount: 2,
        promptTokens: null, completionTokens: null, costCny: null,
        steps: [step(1), step(2, {
          stepType: 'TOOL', name: 'searchKnowledgeBase', success: false, error: '检索超时',
          promptTokens: null, completionTokens: null,
        })],
      });
      return savedRun;
    },
  });

  await page.goto(`/coach?sessionId=${completedSession}`);
  await expect(page.getByRole('alert')).toContainText('历史服务暂不可用');
  loadFailed = false;
  await page.getByRole('button', { name: '重试加载历史' }).click();
  await expect(page.getByRole('heading', { name: '运行 #199 · 已生成' })).toBeVisible();
  await page.getByRole('button', { name: '生成学习计划', exact: true }).click();
  const detail = page.getByRole('region', { name: '运行 #200 · 生成失败' });
  await expect(detail.getByRole('alert')).toContainText('Run ID 200 · 错误码 7007');
  await expect(detail.getByRole('alert')).toContainText('知识库工具执行失败');
  await expect(detail).toContainText('输入 tokens 未知 · 输出 tokens 未知 · 成本 未知');
  await expect(detail.getByRole('listitem').nth(0)).toContainText('成功');
  await expect(detail.getByRole('listitem').nth(1)).toContainText('检索超时');
  await expect(detail.getByRole('region', { name: '学习计划' })).toHaveCount(0);
  const history = page.getByRole('region', { name: '历史运行' });
  await history.getByRole('button', { name: /运行 #199/ }).click();
  await expect(page.getByRole('heading', { name: '本周复习' })).toBeVisible();
  await history.getByRole('button', { name: /运行 #200/ }).click();
  await expect(detail.getByRole('alert')).toBeVisible();
});

test('切换会话隔离迟到的历史和生成响应，切回可查看原会话的结果', async ({ page }) => {
  const historyRequested = deferred();
  const releaseHistory = deferred();
  const generationRequested = deferred();
  const releaseGeneration = deferred();
  await mockCoach(page, {
    history: async sessionId => {
      if (sessionId === legacySession) return [run(301, sessionId, { plan: '## 旧版会话计划' })];
      expect(sessionId).toBe(completedSession);
      historyRequested.resolve();
      await releaseHistory.promise;
      return [run(300, sessionId, { plan: '## 第一场历史计划' })];
    },
    generate: async sessionId => {
      expect(sessionId).toBe(completedSession);
      generationRequested.resolve();
      await releaseGeneration.promise;
      return run(302, sessionId, { plan: '## 第一场新计划' });
    },
  });

  await page.goto(`/coach?sessionId=${completedSession}`);
  const selector = page.getByRole('combobox', { name: '文字面试会话' });
  const generatedResponse = page.waitForResponse(response =>
    new URL(response.url()).pathname === runsPath && response.request().method() === 'POST',
  );
  try {
    await historyRequested.promise;
    await page.getByRole('button', { name: '生成学习计划', exact: true }).click();
    await generationRequested.promise;
    await selector.selectOption(legacySession);
    await expect(page).toHaveURL(`/coach?sessionId=${legacySession}`);
    await expect(page.getByRole('heading', { name: '旧版会话计划' })).toBeVisible();
  } finally {
    releaseHistory.resolve();
    releaseGeneration.resolve();
  }

  await (await generatedResponse).finished();
  await page.getByRole('button', { name: '刷新历史' }).click();
  await expect(page.getByRole('heading', { name: '旧版会话计划' })).toBeVisible();
  await expect(page.getByRole('heading', { name: /第一场/ })).toHaveCount(0);
  await selector.selectOption(completedSession);
  await expect(page.getByRole('heading', { name: '第一场新计划' })).toBeVisible();
  await expect(page.getByRole('heading', { name: '旧版会话计划' })).toHaveCount(0);
});

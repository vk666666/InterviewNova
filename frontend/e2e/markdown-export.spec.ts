import { readFile } from 'node:fs/promises';
import { expect, type Download, type Page } from '@playwright/test';
import { test } from './authenticated-test';
import type { InterviewDetail } from '../src/api/history';
import type { CoachRunResponse } from '../src/types/interviewCoach';

const time = '2026-12-17T08:00:00Z';
const sessionId = 'markdown-session';
const plan = '## 复习安排\n\n| 日期 | 任务 |\n| --- | --- |\n| 周一 | 线程池 |\n\n```java\nexecutor.shutdown();\n```';

function coachRun(id: number, overrides: Partial<CoachRunResponse> = {}): CoachRunResponse {
  return {
    id, sessionId, status: 'SUCCEEDED', plan, stepCount: 0, steps: [],
    promptTokens: null, completionTokens: null, costCny: null, error: null, traceId: null,
    startedAt: time, finishedAt: time, ...overrides,
  };
}

function report(): InterviewDetail {
  return {
    id: 1, sessionId, totalQuestions: 2, status: 'EVALUATED', evaluateStatus: 'COMPLETED',
    overallScore: 0, overallFeedback: '需要补充线程池和并发基础。', createdAt: time, completedAt: time,
    strengths: ['表达清楚'], improvements: ['补充原理\n结合项目举例'],
    answers: [
      { questionIndex: 1, question: '什么是 CAS？', category: '并发', userAnswer: '', score: 0,
        feedback: '', answeredAt: time },
      { questionIndex: 0, question: '解释线程池拒绝策略。', category: 'Java',
        userAnswer: '```java\nexecutor.shutdown();\n```', score: 0, feedback: '需要说明饱和时的行为。',
        referenceAnswer: 'AbortPolicy 抛出异常。', keyPoints: ['拒绝时机', '调用方执行策略'], answeredAt: time },
    ],
  };
}

async function downloadedText(download: Download): Promise<string> {
  expect(await download.failure()).toBeNull();
  const path = await download.path();
  expect(path).not.toBeNull();
  return readFile(path!, 'utf8');
}

async function mockCoach(page: Page, runs: CoachRunResponse[]) {
  await page.route(url => url.pathname.startsWith('/api/'), async route => {
    const path = new URL(route.request().url()).pathname;
    const data = path === '/api/interview/sessions'
      ? [{ sessionId, status: 'EVALUATED', evaluateStatus: 'COMPLETED', overallScore: 80,
          totalQuestions: 2, difficulty: 'MEDIUM', skillId: 'java', createdAt: time }]
      : runs;
    await route.fulfill({ json: { code: 200, message: 'success', data } });
  });
  await page.goto(`/coach?sessionId=${sessionId}`);
}

test('导出当前选中的学习计划，保留中文、Markdown 表格和代码块', async ({ page }) => {
  await mockCoach(page, [coachRun(102), coachRun(101, { plan: '## 旧计划\n\n- 复习 GC Roots' })]);
  const button = page.getByRole('button', { name: '导出学习计划 Markdown' });
  const downloadPromise = page.waitForEvent('download');
  await button.click();
  const download = await downloadPromise;
  expect(download.suggestedFilename()).toBe(`复习计划-${sessionId}-102.md`);
  expect(await downloadedText(download)).toContain(plan);

  await page.getByRole('button', { name: /运行 #101 · 已生成/ }).click();
  const oldDownloadPromise = page.waitForEvent('download');
  await button.click();
  const oldDownload = await oldDownloadPromise;
  expect(oldDownload.suggestedFilename()).toBe(`复习计划-${sessionId}-101.md`);
  const oldText = await downloadedText(oldDownload);
  expect(oldText).toContain('复习 GC Roots');
  expect(oldText).not.toContain('executor.shutdown()');
});

test('失败、生成中及空白学习计划不显示导出按钮', async ({ page }) => {
  await mockCoach(page, [
    coachRun(103, { status: 'FAILED', error: '生成失败' }),
    coachRun(102, { status: 'RUNNING', finishedAt: null }),
    coachRun(101, { plan: ' \n ' }),
  ]);
  const button = page.getByRole('button', { name: '导出学习计划 Markdown' });
  await expect(page.getByRole('alert')).toContainText('生成失败');
  await expect(button).toHaveCount(0);
  await page.getByRole('button', { name: /运行 #102 · 生成中/ }).click();
  await expect(page.getByRole('heading', { name: '运行 #102 · 生成中' })).toBeVisible();
  await expect(button).toHaveCount(0);
  await page.getByRole('button', { name: /运行 #101 · 已生成/ }).click();
  await expect(page.getByRole('heading', { name: '运行 #101 · 已生成' })).toBeVisible();
  await expect(button).toHaveCount(0);
});

for (const [kind, path] of [
  ['普通', `/interviews/${sessionId}`],
  ['知识库', `/knowledgebase-interview/7/interviews/${sessionId}`],
]) {
  test(`${kind}面试下载完整报告，保留零分、未回答、参考答案和题目顺序`, async ({ page }) => {
    await page.route(url => url.pathname.startsWith('/api/'), route => route.fulfill({
      json: { code: 200, message: 'success', data: report() },
    }));
    await page.goto(path);
    const downloadPromise = page.waitForEvent('download');
    await page.getByRole('button', { name: '导出面试报告 Markdown' }).click();
    const download = await downloadPromise;
    expect(download.suggestedFilename()).toBe(`面试报告-${sessionId}.md`);
    const text = await downloadedText(download);
    for (const content of ['# 面试评估报告', '总分：0 / 100', '表达清楚', '结合项目举例',
      '（未回答）', 'AbortPolicy 抛出异常。', '调用方执行策略', 'executor.shutdown();']) {
      expect(text).toContain(content);
    }
    expect(text.indexOf('### 第 1 题')).toBeLessThan(text.indexOf('### 第 2 题'));
  });
}

test('未评估的面试详情不提供报告导出', async ({ page }) => {
  await page.route(url => url.pathname.startsWith('/api/'), route => route.fulfill({ json: { code: 200, message: 'success', data: {
    ...report(), status: 'COMPLETED', evaluateStatus: 'PROCESSING', overallScore: null,
  } } }));
  await page.goto(`/interviews/${sessionId}`);
  await expect(page.getByRole('main').getByText('需要补充线程池和并发基础。')).toBeVisible();
  await expect(page.getByRole('button', { name: '导出面试报告 Markdown' })).toHaveCount(0);
});

test('语音面试评估完成后下载 Markdown 报告', async ({ page }) => {
  await page.route(url => url.pathname.startsWith('/api/'), route => route.fulfill({ json: { code: 200, message: 'success', data: {
    evaluateStatus: 'COMPLETED', evaluation: { ...report(), sessionId: 42 },
  } } }));
  await page.goto('/voice-interview/42/evaluation');
  const downloadPromise = page.waitForEvent('download');
  await page.getByRole('button', { name: '导出面试报告 Markdown' }).click();
  const download = await downloadPromise;
  expect(download.suggestedFilename()).toBe('面试报告-42.md');
  const text = await downloadedText(download);
  expect(text).toContain('面试会话：42');
  expect(text).toContain('总分：0 / 100');
  expect(text).toContain('AbortPolicy 抛出异常。');
  expect(text).toContain('创建时间：未记录');
});

test('浏览器下载失败时展示错误并允许再次导出', async ({ page }) => {
  await mockCoach(page, [coachRun(102)]);
  await page.evaluate(() => {
    const original = URL.createObjectURL.bind(URL);
    let first = true;
    URL.createObjectURL = blob => {
      if (first) { first = false; throw new Error('download unavailable'); }
      return original(blob);
    };
  });
  const button = page.getByRole('button', { name: '导出学习计划 Markdown' });
  await button.click();
  await expect(page.getByRole('alert')).toHaveText('导出失败，请重试。');
  const downloadPromise = page.waitForEvent('download');
  await button.click();
  expect(await downloadedText(await downloadPromise)).toContain(plan);
  await expect(page.getByRole('alert')).toHaveCount(0);
});

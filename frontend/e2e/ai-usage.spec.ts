import { expect, test, type Page } from '@playwright/test';
import type { AiUsageSummary } from '../src/types/aiUsage';

const token = `${Buffer.from('1|usage-test|4102444800').toString('base64url')}.test-signature`;

function summary(): AiUsageSummary {
  return {
    enabled: true, from: '2026-12-11', to: '2026-12-17',
    daily: Array.from({ length: 7 }, (_, index) => ({
      date: `2026-12-${11 + index}`, calls: 1, failedCalls: 0,
      promptTokens: 60, completionTokens: 40, totalTokens: 100, costCny: 0.001,
      missingUsageCalls: 0, unpricedCalls: 0,
    })),
    quota: {
      enabled: true, dailyTokensPerUser: 1000, dailyCostCnyPerUser: null,
      usedTokensToday: 100, usedCostCnyToday: 0.001,
      remainingTokensToday: 900, remainingCostCnyToday: null,
    },
  };
}

async function mockSettings(page: Page, usage: () => { code: number; message: string; data: unknown }) {
  await page.addInitScript(value => {
    localStorage.setItem('auth_token', value);
    localStorage.setItem('auth_user', JSON.stringify({ username: 'usage-test', displayName: '用量测试' }));
  }, token);
  await page.route('**/api/**', async route => {
    const path = new URL(route.request().url()).pathname;
    if (!path.startsWith('/api/')) {
      await route.continue();
      return;
    }
    if (path === '/api/ai-usage/me/summary') {
      expect(route.request().headers().authorization).toBe(`Bearer ${token}`);
      await route.fulfill({ json: usage() });
      return;
    }
    const data = path.endsWith('/default-provider')
      ? { defaultProvider: 'test', defaultEmbeddingProvider: '' }
      : path.endsWith('/presets') ? {}
        : path.endsWith('/voice/asr') || path.endsWith('/voice/tts') ? null : [];
    await route.fulfill({ json: { code: 200, message: 'success', data } });
  });
}

test('设置页展示今日用量并切换七天汇总', async ({ page }) => {
  await mockSettings(page, () => ({ code: 200, message: 'success', data: summary() }));
  await page.goto('/settings');
  const card = page.getByRole('region', { name: 'AI 用量' });
  await expect(card.getByText('100', { exact: true })).toBeVisible({ timeout: 15_000 });
  await expect(card.getByRole('progressbar')).toHaveAttribute('aria-valuenow', '10');
  await card.getByRole('button', { name: '近 7 天' }).click();
  await expect(card.getByText('700', { exact: true })).toBeVisible();
  await expect(card.getByRole('table').getByRole('row')).toHaveCount(8);
});

test('缺失用量和费用显示未知而非零', async ({ page }) => {
  const data = summary();
  Object.assign(data.daily[6], {
    promptTokens: null, completionTokens: null, totalTokens: null, costCny: null, missingUsageCalls: 1,
  });
  Object.assign(data.quota, { usedTokensToday: null, usedCostCnyToday: null, remainingTokensToday: null });
  await mockSettings(page, () => ({ code: 200, message: 'success', data }));
  await page.goto('/settings');
  const card = page.getByRole('region', { name: 'AI 用量' });
  await expect(card.getByText('未知', { exact: true })).toHaveCount(2);
  await expect(card).not.toContainText('¥0.000000');
  await expect(card.getByRole('progressbar')).toHaveCount(0);
  await card.getByRole('button', { name: '近 7 天' }).click();
  await expect(card.getByRole('table').getByRole('row').last()).toContainText('未知');
});

test('加载失败后可重试，关闭计量时显示关闭状态', async ({ page }) => {
  let failed = true;
  const data = { ...summary(), enabled: false };
  await mockSettings(page, () => failed
    ? { code: 500, message: '用量服务暂不可用', data: null }
    : { code: 200, message: 'success', data });
  await page.goto('/settings');
  const card = page.getByRole('region', { name: 'AI 用量' });
  await expect(card.getByRole('alert')).toContainText('用量服务暂不可用');
  failed = false;
  await card.getByRole('button', { name: '重试', exact: true }).click();
  await expect(card.getByText('用量统计已关闭')).toBeVisible();
  await expect(card.getByRole('table')).toHaveCount(0);
});

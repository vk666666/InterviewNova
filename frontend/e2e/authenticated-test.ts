import { test as base } from '@playwright/test';

export const test = base.extend<{ authToken: string }>({
  authToken: async ({}, use) => {
    const expiresAt = Math.floor(Date.now() / 1000) + 60 * 60;
    const payload = Buffer.from(`1|e2e-user|${expiresAt}`).toString('base64url');
    // 占位签名仅用于使用模拟上游的浏览器测试。
    const signature = Buffer.alloc(32).toString('base64url');
    await use(`${payload}.${signature}`);
  },
  page: async ({ page, authToken }, use) => {
    await page.addInitScript(token => {
      if (window.location.protocol !== 'http:' && window.location.protocol !== 'https:') return;
      localStorage.setItem('auth_token', token);
      localStorage.setItem('auth_user', JSON.stringify({ username: 'e2e-user', displayName: 'E2E 测试用户' }));
    }, authToken);
    await use(page);
  },
});

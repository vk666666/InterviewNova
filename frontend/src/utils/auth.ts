const AUTH_TOKEN_KEY = 'auth_token';
const AUTH_USER_KEY = 'auth_user';

export interface AuthUser {
  username: string;
  displayName: string;
}

/**
 * 解析令牌中的过期时间（毫秒），令牌格式为 base64url(userId|username|expSeconds).signature。
 */
export function parseTokenExpiry(token: string): number | null {
  const payloadPart = token.split('.')[0];
  if (!payloadPart) {
    return null;
  }
  try {
    const base64 = payloadPart.replace(/-/g, '+').replace(/_/g, '/');
    const padded = base64.padEnd(base64.length + ((4 - (base64.length % 4)) % 4), '=');
    const payload = atob(padded);
    const lastSeparator = payload.lastIndexOf('|');
    if (lastSeparator < 0) {
      return null;
    }
    const expiresAtSeconds = Number(payload.substring(lastSeparator + 1));
    return Number.isFinite(expiresAtSeconds) ? expiresAtSeconds * 1000 : null;
  } catch {
    return null;
  }
}

export function getAuthToken(): string | null {
  return localStorage.getItem(AUTH_TOKEN_KEY);
}

export function saveAuthSession(token: string, user: AuthUser): void {
  localStorage.setItem(AUTH_TOKEN_KEY, token);
  localStorage.setItem(AUTH_USER_KEY, JSON.stringify(user));
}

export function clearAuthSession(): void {
  localStorage.removeItem(AUTH_TOKEN_KEY);
  localStorage.removeItem(AUTH_USER_KEY);
}

export function getStoredUser(): AuthUser | null {
  const raw = localStorage.getItem(AUTH_USER_KEY);
  if (!raw) {
    return null;
  }
  try {
    const parsed = JSON.parse(raw) as Partial<AuthUser>;
    if (typeof parsed.username !== 'string') {
      return null;
    }
    return {
      username: parsed.username,
      displayName: typeof parsed.displayName === 'string' ? parsed.displayName : parsed.username,
    };
  } catch {
    return null;
  }
}

export function isAuthenticated(): boolean {
  const token = getAuthToken();
  if (!token) {
    return false;
  }
  const expiresAt = parseTokenExpiry(token);
  if (expiresAt === null || expiresAt <= Date.now()) {
    clearAuthSession();
    return false;
  }
  return true;
}

/**
 * 登录失效时清理本地会话并跳转登录页。
 */
export function expireAuthSession(): void {
  clearAuthSession();
  if (window.location.pathname !== '/login') {
    window.location.href = '/login';
  }
}
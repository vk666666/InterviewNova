import { request } from './request';
import { clearAuthSession, saveAuthSession } from '../utils/auth';

export interface LoginRequest {
  username: string;
  password: string;
}

export interface LoginResponse {
  token: string;
  username: string;
  displayName: string | null;
  expiresAt: number;
}

export interface RegisterRequest {
  username: string;
  password: string;
  displayName?: string;
}

export interface CurrentUserResponse {
  id: number;
  username: string;
  displayName: string | null;
}

export const authApi = {
  async login(payload: LoginRequest): Promise<LoginResponse> {
    const response = await request.post<LoginResponse>('/api/auth/login', payload);
    saveAuthSession(response.token, {
      username: response.username,
      displayName: response.displayName ?? response.username,
    });
    return response;
  },

  async me(): Promise<CurrentUserResponse> {
    return request.get<CurrentUserResponse>('/api/auth/me');
  },

  async register(payload: RegisterRequest): Promise<LoginResponse> {
    const response = await request.post<LoginResponse>('/api/auth/register', payload);
    saveAuthSession(response.token, {
      username: response.username,
      displayName: response.displayName ?? response.username,
    });
    return response;
  },

  async logout(): Promise<void> {
    try {
      await request.post<void>('/api/auth/logout');
    } catch (error) {
      console.warn('退出登录请求失败，已清理本地登录状态', error);
    } finally {
      clearAuthSession();
    }
  },
};

export default authApi;
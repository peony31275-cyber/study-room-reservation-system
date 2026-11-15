import { apiRequest } from './client';
import type { AccessToken, RegistrationRequest, UserAccount } from './types';

/** POST /api/v1/auth/login. A wrong email or password, and a disabled account, all get 401 INVALID_CREDENTIALS. */
export function login(email: string, password: string): Promise<AccessToken> {
  return apiRequest<AccessToken>('/auth/login', {
    method: 'POST',
    body: { email, password },
    authenticated: false,
  });
}

/** POST /api/v1/auth/register: creates a student account, without signing in (log in next). */
export function register(request: RegistrationRequest): Promise<UserAccount> {
  return apiRequest<UserAccount>('/auth/register', {
    method: 'POST',
    body: { email: request.email, password: request.password, fullName: request.fullName },
    authenticated: false,
  });
}

/** GET /api/v1/users/me: the signed-in account, read from the database on every call. */
export function getMe(token?: string): Promise<UserAccount> {
  return apiRequest<UserAccount>('/users/me', token === undefined ? {} : { token });
}

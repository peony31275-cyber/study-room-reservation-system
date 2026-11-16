import { Navigate, Outlet, useLocation } from 'react-router';
import type { UserAccount } from '../api/types';
import { LoadingState } from '../components/ui/feedback';
import { useAccountQuery } from './account';
import { useAuth } from './authContext';

export interface LoginRedirectState {
  /** Where the student was going when sign-in was needed. */
  readonly from?: string;
  /** Just registered: the sign-in page says so. */
  readonly registered?: boolean;
}

/** Why the student app was shown instead of the page asked for: the admin area needs an administrator. */
export interface StudentNoticeState {
  readonly notice: 'admin-only';
}

/** Where an account starts after signing in, when no particular page was asked for. */
function homeFor(user: UserAccount): string {
  return user.role === 'ADMIN' ? '/admin' : '/';
}

/**
 * Only a path on this site: never another origin ("https://...", "//example.com", or "/\example.com",
 * which browsers read as "//example.com").
 */
function localPath(path: string | undefined, fallback: string): string {
  return path !== undefined && /^\/(?![/\\])/.test(path) ? path : fallback;
}

/**
 * Pages for signed-in accounts only. Without a session (never signed in, signed out, or the token expired
 * or was refused), the student goes to the sign-in page, which brings them back afterwards. The backend
 * checks every request anyway: this only keeps the app from showing pages it can't fill.
 */
export function RequireAuth() {
  const { session } = useAuth();
  const location = useLocation();
  if (session === null) {
    const state: LoginRedirectState = { from: `${location.pathname}${location.search}` };
    return <Navigate to="/login" replace state={state} />;
  }
  return <Outlet />;
}

/**
 * Sign-in and registration. Once a session starts (or if one is running), the account goes on to where it
 * was going, or to its home: the admin dashboard for an administrator, the student dashboard otherwise.
 * This is the one place that redirects after signing in.
 */
export function PublicOnly() {
  const { session } = useAuth();
  const location = useLocation();
  if (session !== null) {
    const home = homeFor(session.user);
    const from = (location.state as LoginRedirectState | null)?.from;
    return <Navigate to={from === undefined || from === '/' ? home : localPath(from, home)} replace />;
  }
  return <Outlet />;
}

/**
 * The admin area: administrators only. The role comes from GET /api/v1/users/me, read again whenever the
 * area is entered (and after any 403, by the AuthProvider); a role in the token is never trusted. A
 * student, or an administrator the server no longer recognizes as one, goes to the student app, which says
 * why. This is navigation only: every admin endpoint is refused to non-administrators by the server.
 */
export function RequireAdmin() {
  const { user } = useAuth();
  const account = useAccountQuery({ fresh: true });
  if (user?.role === 'ADMIN') {
    return <Outlet />;
  }
  if (account.isPending) {
    // A student session: its role is read again first, in case the account was made an administrator.
    return <LoadingState label="Checking your access…" />;
  }
  const state: StudentNoticeState = { notice: 'admin-only' };
  return <Navigate to="/" replace state={state} />;
}

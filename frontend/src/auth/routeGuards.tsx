import { Navigate, Outlet, useLocation } from 'react-router';
import { useAuth } from './authContext';

export interface LoginRedirectState {
  /** Where the student was going when sign-in was needed. */
  readonly from?: string;
  /** Just registered: the sign-in page says so. */
  readonly registered?: boolean;
}

/**
 * Only a path on this site: never another origin ("https://...", "//example.com", or "/\example.com",
 * which browsers read as "//example.com").
 */
function localPath(path: string | undefined): string {
  return path !== undefined && /^\/(?![/\\])/.test(path) ? path : '/';
}

/**
 * Pages for signed-in students only. Without a session (never signed in, signed out, or the token expired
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
 * Sign-in and registration. Once a session starts (or if one is running), the student goes on to where
 * they were going, or to the dashboard: this is the one place that redirects after signing in.
 */
export function PublicOnly() {
  const { session } = useAuth();
  const location = useLocation();
  if (session !== null) {
    const state = location.state as LoginRedirectState | null;
    return <Navigate to={localPath(state?.from)} replace />;
  }
  return <Outlet />;
}

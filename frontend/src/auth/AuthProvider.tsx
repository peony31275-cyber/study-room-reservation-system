import { useQueryClient } from '@tanstack/react-query';
import { useCallback, useEffect, useMemo, useSyncExternalStore, type ReactNode } from 'react';
import { getMe, login } from '../api/auth';
import { accountQueryKey, fetchAccount } from './account';
import { AuthContext, type AuthContextValue } from './authContext';
import { onSessionForbidden } from './connectApi';
import { sessionStore } from './session';

async function startSession(email: string, password: string): Promise<void> {
  const token = await login(email, password);
  const user = await getMe(token.accessToken);
  sessionStore.start({ token: token.accessToken, expiresAt: Date.now() + token.expiresIn * 1000, user });
}

export function AuthProvider({ children }: { readonly children: ReactNode }) {
  const state = useSyncExternalStore(sessionStore.subscribe, sessionStore.getState);
  const queryClient = useQueryClient();
  const { session } = state;

  // When a session ends, everything cached for it goes too: nothing of one account is shown to the next.
  useEffect(() => {
    if (session === null) {
      queryClient.clear();
    }
  }, [session, queryClient]);

  // Administrators' data stays only while the account is an administrator.
  const role = session?.user.role;
  useEffect(() => {
    if (role !== 'ADMIN') {
      queryClient.removeQueries({ queryKey: ['admin'] });
    }
  }, [role, queryClient]);

  // A request refused with 403: the account's role may have changed since it was read, so it's read again.
  // An administrator demoted while signed in loses the admin pages at the server's first refusal.
  useEffect(
    () =>
      onSessionForbidden(() => {
        void queryClient
          .query({ queryKey: accountQueryKey, queryFn: fetchAccount, staleTime: 0 })
          .catch(() => undefined);
      }),
    [queryClient],
  );

  // The token's expiry ends the session even if no request notices it first.
  useEffect(() => {
    if (session === null) {
      return undefined;
    }
    const timer = window.setTimeout(
      () => {
        sessionStore.end('expired');
      },
      Math.max(0, session.expiresAt - Date.now()),
    );
    return () => {
      window.clearTimeout(timer);
    };
  }, [session]);

  const signIn = useCallback((email: string, password: string) => startSession(email, password), []);

  const signOut = useCallback(() => {
    sessionStore.end('signed-out');
  }, []);

  const clearNotice = useCallback(() => {
    sessionStore.clearNotice();
  }, []);

  const value = useMemo<AuthContextValue>(
    () => ({
      session,
      user: session?.user ?? null,
      signedOutBecause: state.signedOutBecause,
      signIn,
      signOut,
      clearNotice,
    }),
    [session, state.signedOutBecause, signIn, signOut, clearNotice],
  );

  return <AuthContext.Provider value={value}>{children}</AuthContext.Provider>;
}

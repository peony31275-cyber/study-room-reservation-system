import type { UserAccount } from '../api/types';

export interface Session {
  readonly token: string;
  /** When the token expires, in milliseconds since the epoch. */
  readonly expiresAt: number;
  readonly user: UserAccount;
}

export type SignOutReason = 'signed-out' | 'expired';

export interface AuthState {
  readonly session: Session | null;
  /** Why the last session ended, for the sign-in page's notice. */
  readonly signedOutBecause: SignOutReason | null;
}

/**
 * The session, in memory only. The access token is never written to localStorage, sessionStorage or a
 * cookie: it ends with the tab, can't be read back later by anything else running on this origin, and
 * cookies never carry it (so no CSRF exposure). The price: reloading the page ends the session, and the
 * student signs in again. The backend has no refresh token, and none is invented here.
 */
let state: AuthState = { session: null, signedOutBecause: null };
const listeners = new Set<() => void>();

function sameAccount(a: UserAccount, b: UserAccount): boolean {
  return a.id === b.id && a.email === b.email && a.fullName === b.fullName && a.role === b.role;
}

function update(next: AuthState): void {
  state = next;
  for (const listener of listeners) {
    listener();
  }
}

export const sessionStore = {
  getState: (): AuthState => state,

  subscribe: (listener: () => void): (() => void) => {
    listeners.add(listener);
    return () => {
      listeners.delete(listener);
    };
  },

  start: (session: Session): void => {
    update({ session, signedOutBecause: null });
  },

  end: (reason: SignOutReason): void => {
    if (state.session === null && state.signedOutBecause === reason) {
      return;
    }
    update({ session: null, signedOutBecause: state.session === null ? state.signedOutBecause : reason });
  },

  /**
   * The account as GET /users/me reports it now, for the session it was read with: its role may have
   * changed since sign-in. The token and the session's end stay as they are.
   */
  updateUser: (token: string, user: UserAccount): void => {
    const session = state.session;
    if (session?.token !== token || sameAccount(session.user, user)) {
      return;
    }
    update({ ...state, session: { ...session, user } });
  },

  /** The bearer token, unless there's no session or its token has expired by the clock. */
  token: (): string | null => {
    const session = state.session;
    return session !== null && session.expiresAt > Date.now() ? session.token : null;
  },

  clearNotice: (): void => {
    if (state.signedOutBecause !== null) {
      update({ ...state, signedOutBecause: null });
    }
  },

  /** Tests only: back to the start. */
  reset: (): void => {
    update({ session: null, signedOutBecause: null });
  },
};

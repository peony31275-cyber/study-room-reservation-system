import { createContext, useContext } from 'react';
import type { UserAccount } from '../api/types';
import type { Session, SignOutReason } from './session';

export interface AuthContextValue {
  readonly session: Session | null;
  readonly user: UserAccount | null;
  readonly signedOutBecause: SignOutReason | null;
  /** Logs in, then reads the account: the session starts only once both succeeded. */
  readonly signIn: (email: string, password: string) => Promise<void>;
  readonly signOut: () => void;
  readonly clearNotice: () => void;
}

export const AuthContext = createContext<AuthContextValue | null>(null);

export function useAuth(): AuthContextValue {
  const value = useContext(AuthContext);
  if (value === null) {
    throw new Error('useAuth must be used inside <AuthProvider>');
  }
  return value;
}

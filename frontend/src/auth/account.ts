import { useQuery } from '@tanstack/react-query';
import { getMe } from '../api/auth';
import type { UserAccount } from '../api/types';
import { sessionStore } from './session';

/** GET /api/v1/users/me in the query cache. */
export const accountQueryKey = ['me'] as const;

/**
 * Reads the signed-in account from the server, which checks it against the database on every request, and
 * keeps the session's copy of it current. The role the app routes by is always one the server reported:
 * the token's own claims are never read, so a role can't outlive a change on the server for longer than
 * it takes the server to refuse a request.
 */
export async function fetchAccount(): Promise<UserAccount> {
  const token = sessionStore.token();
  const user = await getMe();
  if (token !== null) {
    sessionStore.updateUser(token, user);
  }
  return user;
}

/** The account, as the server has it. With `fresh`, it's read again whenever a component using it mounts. */
export function useAccountQuery(options: { readonly fresh?: boolean } = {}) {
  return useQuery({
    queryKey: accountQueryKey,
    queryFn: fetchAccount,
    ...(options.fresh === true ? { staleTime: 0 } : {}),
  });
}

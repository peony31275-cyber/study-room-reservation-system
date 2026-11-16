import { configureApiClient } from '../api/client';
import { sessionStore } from './session';

const forbiddenListeners = new Set<() => void>();

/**
 * Called whenever a request with the session's own token is refused with 403: the account may have lost a
 * role since it was last read. Returns the function that stops listening.
 */
export function onSessionForbidden(listener: () => void): () => void {
  forbiddenListeners.add(listener);
  return () => {
    forbiddenListeners.delete(listener);
  };
}

/**
 * Connects the API client to the session: requests carry its token, a 401 for the token in use ends the
 * session as expired (a 401 for a token already replaced by a new sign-in changes nothing), and a 403 for
 * it tells the listeners, which read the account again.
 */
export function connectApiToSession(): void {
  configureApiClient({
    getToken: () => sessionStore.token(),
    onUnauthorized: (token) => {
      if (sessionStore.getState().session?.token === token) {
        sessionStore.end('expired');
      }
    },
    onForbidden: (token) => {
      if (sessionStore.getState().session?.token === token) {
        for (const listener of forbiddenListeners) {
          listener();
        }
      }
    },
  });
}

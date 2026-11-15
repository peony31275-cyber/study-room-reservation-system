import { configureApiClient } from '../api/client';
import { sessionStore } from './session';

/**
 * Connects the API client to the session: requests carry its token, and a 401 for the token in use ends
 * the session as expired (a 401 for a token already replaced by a new sign-in changes nothing).
 */
export function connectApiToSession(): void {
  configureApiClient({
    getToken: () => sessionStore.token(),
    onUnauthorized: (token) => {
      if (sessionStore.getState().session?.token === token) {
        sessionStore.end('expired');
      }
    },
  });
}

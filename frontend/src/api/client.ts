import { apiBaseUrl } from '../config';
import { ApiError } from './ApiError';

type QueryValue = string | number | boolean | null | undefined | readonly (string | number)[];

export interface RequestOptions {
  readonly method?: 'GET' | 'POST' | 'PATCH' | 'DELETE';
  /** Query parameters; an array repeats the parameter (amenity=A&amenity=B), as the backend expects. */
  readonly query?: Readonly<Record<string, QueryValue>>;
  readonly body?: unknown;
  readonly signal?: AbortSignal;
  /** Send the session's bearer token (the default), or none (login, registration). */
  readonly authenticated?: boolean;
  /** A token to send instead of the session's: the login, before the session exists. */
  readonly token?: string;
}

interface ClientHooks {
  /** The session's bearer token, or null when signed out. */
  readonly getToken: () => string | null;
  /** A request sent with this token got 401: the token expired or its account can no longer sign in. */
  readonly onUnauthorized: (token: string) => void;
  /**
   * A request sent with this token got 403: the account isn't allowed to do this, perhaps because its role
   * changed since it was last read (an administrator demoted while signed in).
   */
  readonly onForbidden: (token: string) => void;
}

let hooks: ClientHooks = {
  getToken: () => null,
  onUnauthorized: () => undefined,
  onForbidden: () => undefined,
};

/** Connects the client to the session (once, at startup). */
export function configureApiClient(next: ClientHooks): void {
  hooks = next;
}

/**
 * An absolute URL on the page's own origin. URLSearchParams encodes a "+" offset as %2B, which the backend
 * needs ("+05:30" would otherwise arrive as " 05:30").
 */
export function apiUrl(path: string, query: RequestOptions['query'] = {}): string {
  const url = new URL(`${apiBaseUrl}${path}`, window.location.origin);
  for (const [name, value] of Object.entries(query)) {
    if (value === undefined || value === null || value === '') {
      continue;
    }
    const values: readonly (string | number | boolean)[] = Array.isArray(value)
      ? (value as readonly (string | number)[])
      : [value as string | number | boolean];
    for (const item of values) {
      url.searchParams.append(name, String(item));
    }
  }
  return url.toString();
}

/**
 * Calls the API: JSON in and out, the bearer token attached, a failure turned into an ApiError (the
 * server's problem details, or a network error). Nothing is logged: no URL, token, body or answer.
 */
export async function apiRequest<T>(path: string, options: RequestOptions = {}): Promise<T> {
  const { method = 'GET', query, body, signal, authenticated = true } = options;
  const headers = new Headers({ Accept: 'application/json, application/problem+json' });
  if (body !== undefined) {
    headers.set('Content-Type', 'application/json');
  }
  const token = options.token ?? (authenticated ? hooks.getToken() : null);
  if (token !== null) {
    headers.set('Authorization', `Bearer ${token}`);
  }

  let response: Response;
  try {
    response = await fetch(apiUrl(path, query), {
      method,
      headers,
      body: body === undefined ? null : JSON.stringify(body),
      signal: signal ?? null,
      // Credentials travel in the Authorization header only; cookies are never sent.
      credentials: 'omit',
      cache: 'no-store',
    });
  } catch (error) {
    if (signal?.aborted === true) {
      throw error;
    }
    throw ApiError.network();
  }

  if (!response.ok) {
    const error = await ApiError.fromResponse(response);
    if (token !== null && options.token === undefined) {
      if (response.status === 401) {
        hooks.onUnauthorized(token);
      } else if (response.status === 403) {
        hooks.onForbidden(token);
      }
    }
    throw error;
  }
  if (response.status === 204) {
    return undefined as T;
  }
  const text = await response.text();
  return (text === '' ? undefined : JSON.parse(text)) as T;
}

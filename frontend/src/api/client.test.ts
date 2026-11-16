import { http, HttpResponse } from 'msw';
import { describe, expect, it } from 'vitest';
import { sessionStore } from '../auth/session';
import { BASE, problem, requests, STUDENT, STUDENT_TOKEN } from '../test/fakeApi';
import { signIn } from '../test/render';
import { server } from '../test/server';
import { ApiError, outcomeUnknown } from './ApiError';
import { apiRequest, apiUrl } from './client';
import { describeError } from './errorMessages';

async function failureOf(promise: Promise<unknown>): Promise<ApiError> {
  try {
    await promise;
  } catch (error) {
    if (error instanceof ApiError) {
      return error;
    }
    throw error;
  }
  throw new Error('The request succeeded');
}

describe('the API client', () => {
  it('sends the session’s bearer token, and JSON', async () => {
    signIn();
    const me = await apiRequest('/users/me');
    expect(me).toEqual(STUDENT);
    server.use(
      http.post(`${BASE}/echo`, async ({ request }) =>
        HttpResponse.json({
          authorization: request.headers.get('Authorization'),
          contentType: request.headers.get('Content-Type'),
          body: await request.json(),
        }),
      ),
    );
    expect(await apiRequest('/echo', { method: 'POST', body: { a: 1 } })).toEqual({
      authorization: `Bearer ${STUDENT_TOKEN}`,
      contentType: 'application/json',
      body: { a: 1 },
    });
  });

  it('encodes a + offset as %2B and repeats array parameters', () => {
    const url = new URL(
      apiUrl('/rooms/1/availability', {
        startTime: '2026-11-20T23:30:00+05:30',
        amenity: ['WHITEBOARD', 'PROJECTOR'],
        floor: undefined,
      }),
    );
    expect(url.search).toBe(
      '?startTime=2026-11-20T23%3A30%3A00%2B05%3A30&amenity=WHITEBOARD&amenity=PROJECTOR',
    );
    expect(url.searchParams.get('startTime')).toBe('2026-11-20T23:30:00+05:30');
  });

  it('turns a problem response into an ApiError with the server’s code, detail and field errors', async () => {
    server.use(
      http.post(`${BASE}/auth/register`, () =>
        problem(400, 'VALIDATION_FAILED', 'The request is invalid.', {
          fieldErrors: [{ field: 'email', message: 'must be a well-formed email address' }, { bogus: true }],
        }),
      ),
    );
    const error = await failureOf(
      apiRequest('/auth/register', { method: 'POST', body: {}, authenticated: false }),
    );
    expect(error.status).toBe(400);
    expect(error.code).toBe('VALIDATION_FAILED');
    expect(error.fieldErrors).toEqual([{ field: 'email', message: 'must be a well-formed email address' }]);
    expect(error.fieldError('email')).toBe('must be a well-formed email address');
  });

  it('reads Retry-After from a 503', async () => {
    signIn();
    server.use(
      http.post(`${BASE}/reservations`, () =>
        HttpResponse.json(
          { status: 503, code: 'TEMPORARILY_UNAVAILABLE', detail: 'Try again.' },
          { status: 503, headers: { 'Retry-After': '2', 'Content-Type': 'application/problem+json' } },
        ),
      ),
    );
    const error = await failureOf(apiRequest('/reservations', { method: 'POST', body: {} }));
    expect(error.retryAfterSeconds).toBe(2);
    expect(describeError(error).message).toMatch(/nothing was changed/);
  });

  it('falls back on the status for an answer without a problem body, and never shows a 5xx detail', async () => {
    signIn();
    server.use(
      http.get(`${BASE}/rooms`, () => new HttpResponse('<html>Bad gateway</html>', { status: 502 })),
    );
    const error = await failureOf(apiRequest('/rooms'));
    expect(error.code).toBe('INTERNAL_SERVER_ERROR');
    expect(describeError(error).message).not.toMatch(/html/i);
  });

  it('reports a request that got no answer as a network error', async () => {
    signIn();
    server.use(http.get(`${BASE}/rooms`, () => HttpResponse.error()));
    const error = await failureOf(apiRequest('/rooms'));
    expect(error.status).toBe(0);
    expect(error.code).toBe('NETWORK_ERROR');
    expect(describeError(error).title).toBe('Can’t reach the server');
    // The request may have reached the server before the connection failed: nothing claims it didn't.
    expect(describeError(error).message).not.toMatch(/nothing was changed/i);
    expect(describeError(error).message).toContain('check whether it was saved');
    expect(outcomeUnknown(error)).toBe(true);
  });

  it('says that a change may or may not have been made when the proxy gave up waiting (504)', async () => {
    signIn();
    server.use(
      http.delete(`${BASE}/reservations/7`, () =>
        problem(
          504,
          'BACKEND_TIMEOUT',
          'The application server did not answer in time. The request may or may not have taken effect.',
        ),
      ),
    );
    const error = await failureOf(apiRequest('/reservations/7', { method: 'DELETE' }));
    expect(error.status).toBe(504);
    expect(describeError(error)).toEqual({
      title: 'No answer in time',
      message:
        'The server didn’t answer in time. A change you were making may or may not have been saved: check before you try again.',
    });
    expect(outcomeUnknown(error)).toBe(true);
  });

  it('knows which failures leave a change’s outcome unknown', async () => {
    signIn();
    const outcomes: Record<string, boolean> = {};
    for (const [status, code] of [
      [400, 'VALIDATION_FAILED'],
      [409, 'SEAT_ALREADY_RESERVED'],
      [500, 'INTERNAL_SERVER_ERROR'],
      [502, 'BACKEND_UNAVAILABLE'],
      [503, 'SERVER_BUSY'],
    ] as const) {
      server.use(http.get(`${BASE}/rooms`, () => problem(status, code, 'detail')));
      outcomes[code] = outcomeUnknown(await failureOf(apiRequest('/rooms')));
    }
    // A 503 is answered only when nothing was changed; any other 5xx doesn't say.
    expect(outcomes).toEqual({
      VALIDATION_FAILED: false,
      SEAT_ALREADY_RESERVED: false,
      INTERNAL_SERVER_ERROR: true,
      BACKEND_UNAVAILABLE: true,
      SERVER_BUSY: false,
    });
  });

  it('ends the session when the server refuses its token', async () => {
    signIn();
    server.use(
      http.get(`${BASE}/rooms`, () => problem(401, 'INVALID_ACCESS_TOKEN', 'The token has expired.')),
    );
    await failureOf(apiRequest('/rooms'));
    expect(sessionStore.getState().session).toBeNull();
    expect(sessionStore.getState().signedOutBecause).toBe('expired');
  });

  it('ends only the session whose token was refused, not one started since', async () => {
    signIn();
    let respond: () => void = () => undefined;
    const answered = new Promise<void>((resolve) => {
      respond = resolve;
    });
    server.use(
      http.get(`${BASE}/rooms`, async () => {
        await answered;
        return problem(401, 'INVALID_ACCESS_TOKEN', 'The token has expired.');
      }),
    );
    const refused = failureOf(apiRequest('/rooms'));
    // While the old token's request is under way, the student signs in again.
    sessionStore.start({ token: 'a-newer-token', expiresAt: Date.now() + 3_600_000, user: STUDENT });
    respond();
    expect((await refused).status).toBe(401);
    expect(sessionStore.token()).toBe('a-newer-token');
    expect(sessionStore.getState().signedOutBecause).toBeNull();
  });

  it('leaves the session alone for a failed sign-in (401 without a token)', async () => {
    const error = await failureOf(
      apiRequest('/auth/login', {
        method: 'POST',
        body: { email: 'x@y.z', password: 'nope' },
        authenticated: false,
      }),
    );
    expect(error.code).toBe('INVALID_CREDENTIALS');
    expect(sessionStore.getState().signedOutBecause).toBeNull();
    expect(requests.at(-1)?.url.pathname).toBe('/api/v1/auth/login');
  });
});

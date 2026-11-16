import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { render, screen } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { createMemoryRouter, RouterProvider, useLocation } from 'react-router';
import { vi } from 'vitest';
import type { UserAccount } from '../api/types';
import { AuthProvider } from '../auth/AuthProvider';
import { sessionStore } from '../auth/session';
import { appRouteObjects } from '../router';
import { ADMIN, ADMIN_TOKEN, STUDENT, STUDENT_TOKEN } from './fakeApi';

/** Monday 16 November 2026, 09:00 in Los Angeles (PST, -08:00); the test process itself runs in Tokyo. */
export const NOW = '2026-11-16T17:00:00Z';

/** Freezes Date (and Temporal.Now, which reads it) at an instant; timers keep running for real. */
export function freezeTime(at: string = NOW): void {
  vi.useFakeTimers({ toFake: ['Date'], now: new Date(at) });
}

/** Starts a session as the fake API's student, or as its administrator. */
export function signIn(account: UserAccount = STUDENT): void {
  const token = account.id === ADMIN.id ? ADMIN_TOKEN : STUDENT_TOKEN;
  sessionStore.start({ token, expiresAt: Date.now() + 3_600_000, user: account });
}

function LocationProbe() {
  const location = useLocation();
  return (
    <output data-testid="location" hidden>
      {location.pathname}
      {location.search}
    </output>
  );
}

interface RenderOptions {
  /** False: nobody is signed in. Otherwise the account in `as`. */
  readonly signedIn?: boolean;
  /** The account signed in: the student (the default) or the administrator. */
  readonly as?: 'student' | 'admin';
  /** History state for the first entry, as a redirect would have left it. */
  readonly state?: unknown;
}

/**
 * The whole app (routes, guards, layouts) at a path, against the fake API, in a data router as in main.tsx.
 */
export function renderApp(path: string, options: RenderOptions = {}) {
  if (options.signedIn ?? true) {
    signIn(options.as === 'admin' ? ADMIN : STUDENT);
  }
  const queryClient = new QueryClient({
    defaultOptions: { queries: { retry: false, staleTime: 30_000 }, mutations: { retry: false } },
  });
  const router = createMemoryRouter(appRouteObjects(<LocationProbe />), {
    initialEntries: [options.state === undefined ? path : { pathname: path, state: options.state }],
  });
  const user = userEvent.setup();
  render(
    <QueryClientProvider client={queryClient}>
      <AuthProvider>
        <RouterProvider router={router} />
      </AuthProvider>
    </QueryClientProvider>,
  );
  return { user, queryClient, router };
}

/**
 * Loads the admin area's chunk (lazy in the app) before a test file's tests, so they don't race its first
 * import. Each page still renders once it has loaded: wait for its heading before querying it.
 */
export async function preloadAdminArea(): Promise<void> {
  await import('../pages/admin/adminArea');
}

/** The router's current path and query, as the app sees them. */
export function currentLocation(): string {
  return screen.getByTestId('location').textContent;
}

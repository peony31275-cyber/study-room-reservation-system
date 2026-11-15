import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { render, screen } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { MemoryRouter, useLocation } from 'react-router';
import { vi } from 'vitest';
import { AppRoutes } from '../AppRoutes';
import { AuthProvider } from '../auth/AuthProvider';
import { sessionStore } from '../auth/session';
import { STUDENT, STUDENT_TOKEN } from './fakeApi';

/** Monday 16 November 2026, 09:00 in Los Angeles (PST, -08:00); the test process itself runs in Tokyo. */
export const NOW = '2026-11-16T17:00:00Z';

/** Freezes Date (and Temporal.Now, which reads it) at an instant; timers keep running for real. */
export function freezeTime(at: string = NOW): void {
  vi.useFakeTimers({ toFake: ['Date'], now: new Date(at) });
}

export function signIn(): void {
  sessionStore.start({ token: STUDENT_TOKEN, expiresAt: Date.now() + 3_600_000, user: STUDENT });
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

/** The whole app (routes, guards, layout) at a path, against the fake API. */
export function renderApp(path: string, options: { signedIn?: boolean; state?: unknown } = {}) {
  if (options.signedIn ?? true) {
    signIn();
  }
  const queryClient = new QueryClient({
    defaultOptions: { queries: { retry: false, staleTime: 30_000 }, mutations: { retry: false } },
  });
  const user = userEvent.setup();
  render(
    <QueryClientProvider client={queryClient}>
      <AuthProvider>
        <MemoryRouter
          initialEntries={[options.state === undefined ? path : { pathname: path, state: options.state }]}
        >
          <AppRoutes />
          <LocationProbe />
        </MemoryRouter>
      </AuthProvider>
    </QueryClientProvider>,
  );
  return { user, queryClient };
}

/** The router's current path and query, as the app sees them. */
export function currentLocation(): string {
  return screen.getByTestId('location').textContent;
}

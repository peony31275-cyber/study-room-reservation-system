import '@testing-library/jest-dom/vitest';
import { cleanup } from '@testing-library/react';
import { afterAll, afterEach, beforeAll, vi } from 'vitest';
import { connectApiToSession } from '../auth/connectApi';
import { sessionStore } from '../auth/session';
import { resetFakeApi } from './fakeApi';
import { server } from './server';

connectApiToSession();

// jsdom doesn't scroll; the app scrolls to the top when paging.
window.scrollTo = () => undefined;

beforeAll(() => {
  server.listen({ onUnhandledRequest: 'error' });
});

afterEach(() => {
  cleanup();
  server.resetHandlers();
  sessionStore.reset();
  resetFakeApi();
  vi.useRealTimers();
});

afterAll(() => {
  server.close();
});

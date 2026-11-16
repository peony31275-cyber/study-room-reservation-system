import '@testing-library/jest-dom/vitest';
import { cleanup, configure } from '@testing-library/react';
import { afterAll, afterEach, beforeAll, vi } from 'vitest';
import { connectApiToSession } from '../auth/connectApi';
import { sessionStore } from '../auth/session';
import { resetFakeApi } from './fakeApi';
import { server } from './server';

connectApiToSession();

// findBy and waitFor wait up to 3 s: a page that loads a lazy chunk on a busy machine can take longer than 1 s.
configure({ asyncUtilTimeout: 3000 });

// jsdom doesn't scroll; the app scrolls to the top when paging, and to messages that appear.
window.scrollTo = () => undefined;
Element.prototype.scrollIntoView = () => undefined;

beforeAll(() => {
  server.listen({ onUnhandledRequest: 'error' });
});

afterEach(async () => {
  cleanup();
  // Requests a test left in flight reach the fake before it's reset for the next test, not after.
  await new Promise((resolve) => setTimeout(resolve, 20));
  server.resetHandlers();
  sessionStore.reset();
  resetFakeApi();
  vi.useRealTimers();
});

afterAll(() => {
  server.close();
});

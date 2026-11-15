import { setupServer } from 'msw/node';
import { handlers } from './fakeApi';

/** The fake API for every test; a request it doesn't handle fails the test. */
export const server = setupServer(...handlers);

import { defineConfig, devices } from '@playwright/test';

/**
 * Browser smoke tests against the real stack: this app's dev server (and its /api proxy) in front of the
 * running Spring Boot backend and its database. Start the backend first; see e2e/smoke.spec.ts for the
 * environment variables the tests need.
 *
 * The installed Microsoft Edge is used by default, so no browser download is needed on Windows. Set
 * E2E_BROWSER_CHANNEL=chrome for Google Chrome, or run `npx playwright install chromium` and set
 * E2E_BROWSER_CHANNEL=chromium.
 */
export default defineConfig({
  testDir: './e2e',
  timeout: 60_000,
  expect: { timeout: 10_000 },
  // One student account, one database: the tests run one after another.
  workers: 1,
  fullyParallel: false,
  retries: 0,
  forbidOnly: true,
  reporter: [['list']],
  use: {
    baseURL: process.env.E2E_BASE_URL ?? 'http://localhost:5173',
    // No traces or videos: a trace records request bodies and headers, so the password and the token.
    trace: 'off',
    video: 'off',
    screenshot: 'only-on-failure',
  },
  projects: [
    {
      name: 'desktop',
      use: { ...devices['Desktop Edge'], channel: process.env.E2E_BROWSER_CHANNEL ?? 'msedge' },
    },
  ],
  webServer: {
    command: 'npm run dev',
    url: 'http://localhost:5173',
    reuseExistingServer: true,
    timeout: 60_000,
  },
});

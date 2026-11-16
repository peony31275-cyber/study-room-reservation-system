import { defineConfig, devices } from '@playwright/test';

/**
 * Browser smoke tests against the real stack: by default this app's dev server (and its /api proxy) in
 * front of the running Spring Boot backend and its database. Start the backend first; see
 * e2e/smoke.spec.ts for the environment variables the tests need.
 *
 * E2E_BASE_URL points the tests at another server instead, such as the containers of deploy/compose.yaml
 * (http://127.0.0.1:8088); then no dev server is started. E2E_DEPLOYED=1 adds e2e/deployment.spec.ts,
 * which checks what only the production setup does (Nginx's headers and fallbacks).
 *
 * The installed Microsoft Edge is used by default, so no browser download is needed on Windows. Set
 * E2E_BROWSER_CHANNEL=chrome for Google Chrome, or run `npx playwright install chromium` and set
 * E2E_BROWSER_CHANNEL=chromium.
 */
const devServerUrl = 'http://localhost:5173';
const baseURL = process.env.E2E_BASE_URL ?? devServerUrl;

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
    baseURL,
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
  // The dev server, started unless one is running already; none when the tests target another server.
  webServer:
    baseURL === devServerUrl
      ? { command: 'npm run dev', url: devServerUrl, reuseExistingServer: true, timeout: 60_000 }
      : undefined,
});

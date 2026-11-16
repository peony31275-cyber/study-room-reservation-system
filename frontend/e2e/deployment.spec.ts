import { expect, test, type Page } from '@playwright/test';
import { apiToken, signIn, signInAt } from './support';

/**
 * The production setup, as deploy/compose.yaml runs it: the built app behind Nginx, which forwards /api to
 * the backend. These tests check what the deployment adds to the app, seen from a browser: security
 * headers, the history fallback for deep links, caching, and API errors that are never the app's page.
 * The Vite dev server does none of this, so they're skipped unless E2E_DEPLOYED=1.
 *
 * From the environment:
 *   E2E_BASE_URL                the deployment, e.g. http://127.0.0.1:8088
 *   E2E_DEPLOYED=1              run these tests
 *   E2E_EMAIL, E2E_PASSWORD     a student account; the tests need at least one active room, and change nothing
 */
const student = { email: process.env.E2E_EMAIL ?? '', password: process.env.E2E_PASSWORD ?? '' };

test.skip(
  process.env.E2E_DEPLOYED !== '1' || student.email === '' || student.password === '',
  'Set E2E_DEPLOYED=1, E2E_BASE_URL, E2E_EMAIL and E2E_PASSWORD to test a deployment of deploy/compose.yaml.',
);

/** The Content-Security-Policy violations the browser reports from now on. */
function cspViolations(page: Page): string[] {
  const reported: string[] = [];
  page.on('console', (message) => {
    if (message.text().includes('Content Security Policy')) {
      reported.push(message.text());
    }
  });
  return reported;
}

test('a deep link survives a reload, with the security headers and no policy violation', async ({ page }) => {
  const violations = cspViolations(page);
  await signInAt(page, '/rooms', student);
  await expect(page.getByRole('heading', { level: 2, name: /^\d+ rooms?\b/ })).toBeVisible();
  const roomLink = page.getByRole('article').first().getByRole('link');
  const roomName = ((await roomLink.textContent()) ?? '').trim();
  await roomLink.click();
  await expect(page).toHaveURL(/\/rooms\/\d+$/);
  const roomPath = new URL(page.url()).pathname;
  await expect(page.getByRole('heading', { level: 1, name: roomName })).toBeVisible();

  // A reload asks the server for /rooms/{id}: Nginx answers with the app, whose router shows the page.
  const reloaded = await page.reload();
  expect(reloaded?.status()).toBe(200);
  const headers = reloaded?.headers() ?? {};
  expect(headers['content-type']).toContain('text/html');
  expect(headers['content-security-policy']).toContain("default-src 'self'");
  expect(headers['content-security-policy']).toContain("frame-ancestors 'none'");
  expect(headers['x-frame-options']).toBe('DENY');
  expect(headers['x-content-type-options']).toBe('nosniff');
  expect(headers['referrer-policy']).toBe('no-referrer');
  // The page is revalidated on every load, so a new deployment is picked up; no server version is shown.
  expect(headers['cache-control']).toBe('no-cache');
  expect(headers.server).toBe('nginx');

  // The session lived in memory, so the reload asks to sign in again, and leads back to the same room.
  await expect(page).toHaveURL(/\/login$/);
  await signIn(page, student);
  await expect(page).toHaveURL(new RegExp(`${roomPath}$`));
  await expect(page.getByRole('heading', { level: 1, name: roomName })).toBeVisible();
  await expect(page.getByText(/^\d+ of \d+ free for this time$/)).toBeVisible();

  expect(violations).toEqual([]);
});

test('API errors are problem details, never the app; build files are cached, a missing one is a 404', async ({
  request,
}) => {
  // The API keeps its own answers behind the proxy: status codes and RFC 9457 problem details.
  const anonymous = await request.get('/api/v1/rooms');
  expect(anonymous.status()).toBe(401);
  expect(anonymous.headers()['content-type']).toContain('application/problem+json');
  expect(((await anonymous.json()) as { code: string }).code).toBe('AUTHENTICATION_REQUIRED');
  expect(anonymous.headers()['cache-control']).toContain('no-store');

  const token = await apiToken(request, student);
  const unknown = await request.get('/api/v1/no-such-resource', {
    headers: { Authorization: `Bearer ${token}` },
  });
  expect(unknown.status()).toBe(404);
  expect(unknown.headers()['content-type']).toContain('application/problem+json');
  expect(((await unknown.json()) as { code: string }).code).toBe('RESOURCE_NOT_FOUND');

  // Vite's files carry a content hash in their names: cached for a year.
  const page = await request.get('/');
  const script = /src="(\/assets\/[^"]+\.js)"/.exec(await page.text())?.[1] ?? '';
  expect(script).not.toBe('');
  const asset = await request.get(script);
  expect(asset.status()).toBe(200);
  expect(asset.headers()['cache-control']).toBe('public, max-age=31536000, immutable');

  // A build file that doesn't exist is a 404, not the app: a page from an older deployment fails clearly.
  const missing = await request.get('/assets/no-such-chunk.js');
  expect(missing.status()).toBe(404);
  expect(await missing.text()).not.toContain('<div id="root">');
});

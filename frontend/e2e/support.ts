import { expect, type APIRequestContext, type Page } from '@playwright/test';

/** Where to save screenshots of the main pages (optional): E2E_SCREENSHOT_DIR. */
const screenshotDir = process.env.E2E_SCREENSHOT_DIR ?? '';

export async function screenshot(page: Page, name: string): Promise<void> {
  if (screenshotDir !== '') {
    await page.screenshot({ path: `${screenshotDir}/${name}.png` });
  }
}

function endsWith(path: string): RegExp {
  return new RegExp(`${path.replace(/[/?.]/g, '\\$&')}$`);
}

/** Fills in and sends the sign-in form the page shows. */
export async function signIn(
  page: Page,
  account: { readonly email: string; readonly password: string },
): Promise<void> {
  await page.getByRole('textbox', { name: /Email/ }).fill(account.email);
  await page.getByLabel(/^Password/).fill(account.password);
  await page.getByRole('button', { name: 'Sign in' }).click();
}

/**
 * Opens a page, signs in on the sign-in page it leads to (the session is in memory, so a full page load
 * always needs one), and waits to land: back on that page, or on the account's home.
 */
export async function signInAt(
  page: Page,
  path: string,
  account: { readonly email: string; readonly password: string },
  landing: string = path,
): Promise<void> {
  await page.goto(path);
  await expect(page).toHaveURL(/\/login$/);
  await signIn(page, account);
  await expect(page).toHaveURL(endsWith(landing));
}

/** A token for API calls the test makes itself, through the dev server's proxy. Kept in memory, never printed. */
export async function apiToken(
  request: APIRequestContext,
  account: { readonly email: string; readonly password: string },
): Promise<string> {
  const response = await request.post('/api/v1/auth/login', {
    data: { email: account.email, password: account.password },
  });
  expect(response.status()).toBe(200);
  return ((await response.json()) as { accessToken: string }).accessToken;
}

/** Whether the page fits its viewport's width: nothing scrolls sideways. */
export function fitsWidth(page: Page): Promise<boolean> {
  return page.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth);
}

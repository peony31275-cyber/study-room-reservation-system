import { expect, test, type Page } from '@playwright/test';

/**
 * A smoke test of the real thing: the Vite dev server and its /api proxy, the running Spring Boot backend
 * and its PostgreSQL database. Nothing is mocked. It books a real seat for tomorrow and cancels it, so run
 * it against a development database only.
 *
 * Everything account-related comes from the environment, never from the code:
 *   E2E_EMAIL, E2E_PASSWORD        a student account of the running backend (required; else skipped)
 *   E2E_CHECK_IN_RESERVATION_ID    a CONFIRMED reservation of that student inside its check-in window
 *                                  (optional; the check-in test is skipped without it)
 *   E2E_SCREENSHOT_DIR             where to save screenshots of the main pages (optional)
 */
const email = process.env.E2E_EMAIL ?? '';
const password = process.env.E2E_PASSWORD ?? '';
const checkInId = process.env.E2E_CHECK_IN_RESERVATION_ID ?? '';
const screenshotDir = process.env.E2E_SCREENSHOT_DIR ?? '';

test.skip(
  email === '' || password === '',
  'Set E2E_EMAIL and E2E_PASSWORD to a student account of the backend.',
);

async function screenshot(page: Page, name: string): Promise<void> {
  if (screenshotDir !== '') {
    await page.screenshot({ path: `${screenshotDir}/${name}.png` });
  }
}

/** Opens a page, signs in on the sign-in page it leads to, and lands back on that page. */
async function signIn(page: Page, path = '/'): Promise<void> {
  await page.goto(path);
  await expect(page).toHaveURL(/\/login$/);
  await page.getByRole('textbox', { name: /Email/ }).fill(email);
  await page.getByLabel(/^Password/).fill(password);
  await page.getByRole('button', { name: 'Sign in' }).click();
  await expect(page).toHaveURL(new RegExp(`${path.replace(/[/?]/g, '\\$&')}$`));
}

function nav(page: Page) {
  return page.getByRole('navigation', { name: 'Main' });
}

test('a student signs in, books a seat, cancels it and finds it in the history', async ({ page }) => {
  await page.goto('/');
  await expect(page.getByRole('heading', { level: 1, name: 'Sign in' })).toBeVisible();
  await screenshot(page, 'login');
  await signIn(page);
  await expect(
    page.getByRole('heading', { level: 1, name: /^Good (morning|afternoon|evening), / }),
  ).toBeVisible();
  // The token lives in memory only.
  expect(await page.evaluate(() => [localStorage.length, sessionStorage.length, document.cookie])).toEqual([
    0,
    0,
    '',
  ]);

  // Rooms, filtered by the server; the URL keeps the filter.
  await nav(page).getByRole('link', { name: 'Browse rooms' }).click();
  await expect(page.getByRole('heading', { level: 2, name: /^\d+ rooms?\b/ })).toBeVisible();
  // The new page starts at its top, its heading clear of the sticky header, with the focus on its content.
  expect(await page.evaluate(() => window.scrollY)).toBe(0);
  await expect(page.getByRole('main')).toBeFocused();
  await page.getByRole('combobox', { name: 'Room type' }).selectOption('QUIET');
  await expect(page).toHaveURL(/[?&]type=QUIET\b/);
  await expect(page.getByRole('article').first()).toContainText('Quiet study');
  await screenshot(page, 'rooms');

  const roomLink = page.getByRole('article').first().getByRole('link');
  const roomName = ((await roomLink.textContent()) ?? '').trim();
  await roomLink.click();
  await expect(page.getByRole('heading', { level: 1, name: roomName })).toBeVisible();

  // Tomorrow, 10:00 to 11:00 library time.
  await page.getByRole('combobox', { name: 'Date' }).selectOption({ label: 'Tomorrow' });
  await page.getByRole('combobox', { name: 'Start' }).selectOption('10:00');
  await page.getByRole('combobox', { name: 'Length' }).selectOption('60');
  await expect(page.getByText(/^\d+ of \d+ free for this time$/)).toBeVisible();
  const seat = page.getByRole('button', { name: /\bfree\b/ }).first();
  const label = ((await seat.locator('span').first().textContent()) ?? '').trim();
  await seat.click();
  await expect(seat).toHaveAttribute('aria-pressed', 'true');
  await screenshot(page, 'room-details');

  await page.getByRole('button', { name: `Book seat ${label}` }).click();
  const confirm = page.getByRole('dialog', { name: 'Confirm your booking' });
  await expect(confirm).toContainText(roomName);
  await expect(confirm).toContainText('10:00');
  await screenshot(page, 'booking-confirmation');
  await confirm.getByRole('button', { name: 'Confirm booking' }).click();
  await expect(page.getByText('Seat booked')).toBeVisible();
  const href = (await page.getByRole('link', { name: 'View reservation' }).getAttribute('href')) ?? '';
  const id = /^\/reservations\/(\d+)$/.exec(href)?.[1] ?? '';
  expect(id).not.toBe('');
  test.info().annotations.push({ type: 'reservation', description: id });

  // The dashboard lists it among the upcoming reservations, from the server.
  await nav(page).getByRole('link', { name: 'Dashboard' }).click();
  const upcoming = page
    .getByRole('region', { name: 'Upcoming' })
    .getByRole('article', { name: `Reservation ${id}` });
  await expect(upcoming).toContainText(`Seat ${label}`);
  await screenshot(page, 'dashboard');

  await upcoming.getByRole('link', { name: /^Details/ }).click();
  await expect(page).toHaveURL(new RegExp(`/reservations/${id}$`));
  await expect(page.getByRole('heading', { level: 1, name: `Seat ${label} · ${roomName}` })).toBeVisible();
  await expect(page.getByRole('region', { name: 'Cancel' })).toContainText('You can cancel until');
  await expect(page.getByRole('region', { name: 'Check in' })).toContainText('Check-in opens at');
  await screenshot(page, 'reservation-details');

  await page.getByRole('button', { name: 'Cancel reservation' }).click();
  await page
    .getByRole('dialog', { name: 'Cancel this reservation?' })
    .getByRole('button', { name: 'Yes, cancel it' })
    .click();
  await expect(page.getByText('Reservation cancelled')).toBeVisible();
  await expect(page.getByRole('region', { name: 'Details' })).toContainText('by you');

  await nav(page).getByRole('link', { name: 'My reservations' }).click();
  await page.getByRole('link', { name: 'Past & cancelled' }).click();
  await expect(page.getByRole('article', { name: `Reservation ${id}` })).toContainText('Cancelled');
  await screenshot(page, 'my-reservations');

  await nav(page).getByRole('button', { name: 'Sign out' }).click();
  await expect(page.getByText('You’ve signed out.')).toBeVisible();

  // The session is in memory only: a reload asks to sign in again.
  await signIn(page, '/reservations');
  await page.reload();
  await expect(page).toHaveURL(/\/login$/);
});

test('checks in to a reservation inside its check-in window', async ({ page }) => {
  test.skip(checkInId === '', 'Set E2E_CHECK_IN_RESERVATION_ID to a reservation inside its check-in window.');
  // Signing in on the way to the reservation leads back to it.
  await signIn(page, `/reservations/${checkInId}`);
  const checkIn = page.getByRole('region', { name: 'Check in' });
  await expect(checkIn).toContainText('Check-in is open until');
  await checkIn.getByRole('button', { name: 'Check in now' }).click();
  await expect(page.getByRole('region', { name: 'What you can do' })).toContainText('You’re checked in');
  await expect(page.getByRole('region', { name: 'Details' })).toContainText('Checked in');
});

test.describe('at phone width', () => {
  test.use({ viewport: { width: 390, height: 844 }, isMobile: true, hasTouch: true, deviceScaleFactor: 2 });

  test('pages fit the screen, and the menu opens the navigation', async ({ page }) => {
    await signIn(page);
    const fits = () => page.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth);
    expect(await fits()).toBe(true);

    const menu = page.getByRole('button', { name: 'Menu' });
    await expect(menu).toHaveAttribute('aria-expanded', 'false');
    await menu.click();
    await expect(menu).toHaveAttribute('aria-expanded', 'true');
    await nav(page).getByRole('link', { name: 'Browse rooms' }).click();
    await expect(menu).toHaveAttribute('aria-expanded', 'false');
    await expect(page.getByRole('heading', { level: 2, name: /^\d+ rooms?\b/ })).toBeVisible();
    expect(await fits()).toBe(true);

    await page.getByRole('article').first().getByRole('link').click();
    await expect(page.getByText(/^\d+ of \d+ free for this time$/)).toBeVisible();
    expect(await fits()).toBe(true);
    await screenshot(page, 'mobile-room-details');

    await menu.click();
    await nav(page).getByRole('link', { name: 'My reservations' }).click();
    await expect(page.getByRole('heading', { level: 1, name: 'My reservations' })).toBeVisible();
    expect(await fits()).toBe(true);
  });
});

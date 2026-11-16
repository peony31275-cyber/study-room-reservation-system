import { execSync } from 'node:child_process';
import { expect, test, type Page } from '@playwright/test';
import { Temporal } from 'temporal-polyfill';
import { apiToken, fitsWidth, screenshot, signInAt } from './support';

/**
 * The admin area against the real stack: the dev server's proxy, the Spring Boot backend and its database.
 * Nothing is mocked. It creates a temporary room (code TMP-S19-…), with seats and one reservation, and
 * leaves them for the caller to delete, since nothing can be deleted through the API: run it against a
 * development database only, never one with real data.
 *
 * From the environment, never from the code:
 *   E2E_ADMIN_EMAIL, E2E_ADMIN_PASSWORD   an administrator of the backend (required; else skipped)
 *   E2E_EMAIL, E2E_PASSWORD               a student (required): books a seat, and is refused the admin area
 *   E2E_TEMP_ADMIN_EMAIL, E2E_TEMP_ADMIN_PASSWORD, E2E_DEMOTE_COMMAND
 *                                         optional: an administrator account that may be demoted, and a
 *                                         shell command that demotes it in the database while it's signed in
 *   E2E_SCREENSHOT_DIR                    optional: screenshots of the admin pages
 */
const admin = { email: process.env.E2E_ADMIN_EMAIL ?? '', password: process.env.E2E_ADMIN_PASSWORD ?? '' };
const student = { email: process.env.E2E_EMAIL ?? '', password: process.env.E2E_PASSWORD ?? '' };
const tempAdmin = {
  email: process.env.E2E_TEMP_ADMIN_EMAIL ?? '',
  password: process.env.E2E_TEMP_ADMIN_PASSWORD ?? '',
};
const demoteCommand = process.env.E2E_DEMOTE_COMMAND ?? '';
const LIBRARY_ZONE = 'America/Los_Angeles';

test.skip(
  admin.email === '' || admin.password === '' || student.email === '' || student.password === '',
  'Set E2E_ADMIN_EMAIL, E2E_ADMIN_PASSWORD, E2E_EMAIL and E2E_PASSWORD.',
);

/** A screenshot for the docs, without the success notifications of the steps before it. */
async function shot(page: Page, name: string): Promise<void> {
  const dismiss = page.getByRole('button', { name: 'Dismiss notification' });
  while ((await dismiss.count()) > 0) {
    await dismiss.first().click();
  }
  await screenshot(page, name);
}

function sidebar(page: Page) {
  return page.getByRole('navigation', { name: 'Administration' });
}

function bearer(token: string) {
  return { Authorization: `Bearer ${token}` };
}

function apiTimestamp(time: Temporal.ZonedDateTime): string {
  return time.toString({ timeZoneName: 'never', smallestUnit: 'second' });
}

test('an administrator manages a temporary room: create, edit, seats, status, a reservation, a conflict', async ({
  page,
  request,
}) => {
  const code = `TMP-S19-${Date.now().toString(36).toUpperCase().slice(-5)}`;
  test.info().annotations.push({ type: 'room-code', description: code });

  // An administrator starts on the admin overview.
  await signInAt(page, '/', admin, '/admin');
  await expect(page.getByRole('heading', { level: 1, name: 'Overview' })).toBeVisible();
  await expect(page.getByRole('region', { name: 'Rooms' })).toContainText(/\d+ active, open to students/);
  await expect(page.getByRole('region', { name: 'Seats in service' })).toContainText(/in active rooms/);
  await shot(page, 'admin-overview');

  // A new room, created inactive.
  await sidebar(page).getByRole('link', { name: 'Rooms' }).click();
  await page.getByRole('link', { name: 'Add a room' }).click();
  await expect(page.getByRole('heading', { level: 1, name: 'New room' })).toBeVisible();
  await page.getByLabel(/^Code/).fill(code.toLowerCase());
  await page.getByLabel(/^Name/).fill('Temporary Room S19');
  await page.getByLabel(/^Floor/).fill('9');
  await page.getByRole('combobox', { name: 'Room type' }).selectOption('GROUP');
  await page.getByLabel(/^Opens at/).fill('09:00');
  await page.getByLabel(/^Closes at/).fill('17:00');
  await page.getByRole('checkbox', { name: 'Whiteboard' }).check();
  await shot(page, 'admin-new-room');
  await page.getByRole('button', { name: 'Create room' }).click();
  await expect(page.getByRole('heading', { level: 1, name: 'Temporary Room S19' })).toBeVisible();
  await expect(page.getByText('Room created')).toBeVisible();
  const roomId = /\/admin\/rooms\/(\d+)$/.exec(page.url())?.[1] ?? '';
  expect(roomId).not.toBe('');
  test.info().annotations.push({ type: 'room-id', description: roomId });
  await expect(
    page.getByRole('region', { name: 'Status' }).getByText('Inactive', { exact: true }),
  ).toBeVisible();

  // Listed among the inactive rooms, not among the active ones; both kinds in the full list.
  await sidebar(page).getByRole('link', { name: 'Rooms' }).click();
  const status = page.getByRole('combobox', { name: 'Status' });
  await status.selectOption('inactive');
  await expect(page.getByRole('link', { name: 'Temporary Room S19' })).toBeVisible();
  await status.selectOption('active');
  await expect(page.getByRole('link', { name: 'Temporary Room S19' })).toHaveCount(0);
  await expect(page.getByRole('heading', { level: 2, name: /^\d+ rooms?\b/ })).toBeVisible();
  await status.selectOption('all');
  await page.getByRole('combobox', { name: 'Per page' }).selectOption('20');
  await expect(page.getByRole('link', { name: 'Temporary Room S19' })).toBeVisible();
  await shot(page, 'admin-rooms');

  // Its details changed: only what changed is sent, with the version.
  await page.getByRole('link', { name: 'Temporary Room S19' }).click();
  await page.getByRole('link', { name: 'Edit details' }).click();
  await expect(page.getByText(/^Editing version 0\./)).toBeVisible();
  await page.getByLabel(/^Name/).fill('Temporary Room S19 (edited)');
  await page.getByLabel(/^Description/).fill('Created by the browser test, and deleted after it.');
  await page.getByRole('button', { name: 'Save changes' }).click();
  await expect(page.getByRole('heading', { level: 1, name: 'Temporary Room S19 (edited)' })).toBeVisible();
  await expect(page.getByText('Version 1', { exact: true })).toBeVisible();

  // Seats: a row of four, then one changed.
  await page.getByRole('button', { name: 'Add seats' }).click();
  const panel = page.getByRole('form', { name: `Add seats to ${code}` });
  await panel.getByRole('spinbutton', { name: 'Last number' }).fill('4');
  await expect(panel.getByRole('list', { name: 'New seats' })).toContainText('A4');
  await shot(page, 'admin-add-seats');
  await panel.getByRole('button', { name: 'Add 4 new seats' }).click();
  await expect(page.getByText('4 seats added')).toBeVisible();
  const seats = page.getByRole('region', { name: 'Seats' });
  await expect(seats).toContainText('4 in service · 0 retired');
  await seats.getByRole('button', { name: 'Edit seat A1' }).click();
  const seatDialog = page.getByRole('dialog', { name: 'Edit seat A1' });
  await seatDialog.getByRole('checkbox', { name: 'Power outlet' }).check();
  await seatDialog.getByRole('button', { name: 'Save seat' }).click();
  await expect(page.getByText('Seat A1 saved')).toBeVisible();

  // Open to students.
  await page.getByRole('button', { name: 'Activate room' }).click();
  await expect(page.getByText('Room activated')).toBeVisible();
  const statusCard = page.getByRole('region', { name: 'Status' });
  await expect(statusCard.getByText('Active', { exact: true })).toBeVisible();
  await shot(page, 'admin-room');

  // A student books one of its seats for tomorrow, through the API.
  const studentToken = await apiToken(request, student);
  const studentSeats = await request.get(`/api/v1/rooms/${roomId}/seats`, { headers: bearer(studentToken) });
  expect(studentSeats.status()).toBe(200);
  const seatA2 = ((await studentSeats.json()) as { id: number; label: string }[]).find(
    (seat) => seat.label === 'A2',
  );
  expect(seatA2).toBeDefined();
  const start = Temporal.Now.plainDateISO(LIBRARY_ZONE)
    .add({ days: 1 })
    .toZonedDateTime({ timeZone: LIBRARY_ZONE, plainTime: Temporal.PlainTime.from('10:00') });
  const booking = await request.post('/api/v1/reservations', {
    headers: bearer(studentToken),
    data: {
      seatId: seatA2?.id,
      startTime: apiTimestamp(start),
      endTime: apiTimestamp(start.add({ hours: 1 })),
    },
  });
  expect(booking.status()).toBe(201);
  const reservationId = String(((await booking.json()) as { id: number }).id);
  test.info().annotations.push({ type: 'reservation', description: reservationId });

  // Deactivating is refused while that reservation is in effect, and nothing is cancelled.
  await statusCard.getByRole('button', { name: 'Deactivate room' }).click();
  await page
    .getByRole('dialog', { name: `Deactivate ${code}?` })
    .getByRole('button', { name: 'Deactivate room' })
    .click();
  const refusal = statusCard.getByRole('alert');
  await expect(refusal).toContainText('The room still has reservations');
  await expect(refusal).toContainText('no reservation was cancelled');
  await expect(statusCard.getByText('Active', { exact: true })).toBeVisible();
  await shot(page, 'admin-deactivation-refused');

  // The reservation that blocks it, found and cancelled by the administrator, with a reason.
  await refusal.getByRole('link', { name: 'See the reservations that block it' }).click();
  await expect(page.getByRole('heading', { level: 1, name: 'Reservations' })).toBeVisible();
  const row = page.getByRole('row').filter({ hasText: `#${reservationId}` });
  await expect(row).toContainText('Confirmed');
  await row.getByRole('button', { name: `Cancel reservation #${reservationId}` }).click();
  const cancel = page.getByRole('dialog', { name: `Cancel reservation #${reservationId}?` });
  await cancel
    .getByRole('textbox', { name: 'Reason for the student' })
    .fill('Room closed for a browser test');
  await shot(page, 'admin-cancel-reservation');
  await cancel.getByRole('button', { name: 'Cancel reservation' }).click();
  await expect(page.getByText(`Reservation #${reservationId} cancelled`)).toBeVisible();
  // The list showed what blocks the room; the cancelled reservation no longer does.
  await expect(page.getByRole('row').filter({ hasText: `#${reservationId}` })).toHaveCount(0);
  await page.getByRole('button', { name: 'Clear filters' }).first().click();
  const history = page.getByRole('row').filter({ hasText: `#${reservationId}` });
  await expect(history).toContainText('Cancelled');
  await history.getByRole('button', { name: /^Details/ }).click();
  await expect(page.getByText('Room closed for a browser test')).toBeVisible();
  await shot(page, 'admin-reservations');

  // Now it can be deactivated, and activated again.
  await sidebar(page).getByRole('link', { name: 'Rooms' }).click();
  await page.getByRole('spinbutton', { name: 'Floor' }).fill('9');
  await page.getByRole('spinbutton', { name: 'Floor' }).press('Enter');
  await page.getByRole('link', { name: 'Temporary Room S19 (edited)' }).click();
  await page.getByRole('button', { name: 'Deactivate room' }).click();
  await page
    .getByRole('dialog', { name: `Deactivate ${code}?` })
    .getByRole('button', { name: 'Deactivate room' })
    .click();
  await expect(page.getByText('Room deactivated')).toBeVisible();
  await expect(
    page.getByRole('region', { name: 'Status' }).getByText('Inactive', { exact: true }),
  ).toBeVisible();
  await page.getByRole('button', { name: 'Activate room' }).click();
  await expect(
    page.getByRole('region', { name: 'Status' }).getByText('Active', { exact: true }),
  ).toBeVisible();

  // Someone else saves while this form is open: the stale save is refused, and nothing is overwritten.
  await page.getByRole('link', { name: 'Edit details' }).click();
  await expect(page.getByText(/^Editing version \d+\./)).toBeVisible();
  const adminToken = await apiToken(request, admin);
  const current = await request.get(`/api/v1/admin/rooms/${roomId}`, { headers: bearer(adminToken) });
  const { version } = (await current.json()) as { version: number };
  const elsewhere = await request.patch(`/api/v1/admin/rooms/${roomId}`, {
    headers: bearer(adminToken),
    data: { name: 'Temporary Room S19 (changed elsewhere)', version },
  });
  expect(elsewhere.status()).toBe(200);
  await page.getByLabel(/^Floor/).fill('8');
  await page.getByRole('button', { name: 'Save changes' }).click();
  const conflict = page.getByRole('alert').filter({ hasText: 'This room changed while you were editing' });
  await expect(conflict).toContainText('with changes to: Name');
  await expect(page.getByRole('button', { name: 'Save changes' })).toBeDisabled();
  await shot(page, 'admin-edit-conflict');
  await conflict.getByRole('button', { name: 'Load the latest version' }).click();
  await expect(page.getByLabel(/^Name/)).toHaveValue('Temporary Room S19 (changed elsewhere)');
  await expect(page.getByLabel(/^Floor/)).toHaveValue('9');
});

test('a student is refused the admin pages, and the admin API refuses students and visitors', async ({
  page,
  request,
}) => {
  const token = await apiToken(request, student);
  const asStudent = await request.get('/api/v1/admin/rooms', { headers: bearer(token) });
  expect(asStudent.status()).toBe(403);
  expect(((await asStudent.json()) as { code: string }).code).toBe('ACCESS_DENIED');
  const studentChange = await request.post('/api/v1/admin/rooms', {
    headers: bearer(token),
    data: {
      code: 'TMP-S19-NO',
      name: 'Must not exist',
      floor: 1,
      roomType: 'QUIET',
      openingHours: { opensAt: '08:00', closesAt: '20:00' },
    },
  });
  expect(studentChange.status()).toBe(403);
  const anonymous = await request.delete('/api/v1/admin/reservations/1');
  expect(anonymous.status()).toBe(401);

  // In the browser: the admin area sends a student to the student app, which says why.
  await signInAt(page, '/admin', student, '/');
  await expect(page.getByRole('alert')).toContainText('Administrators only');
  await expect(
    page.getByRole('navigation', { name: 'Main' }).getByRole('link', { name: 'Administration' }),
  ).toHaveCount(0);
});

test('an administrator demoted while signed in loses the admin area at the next refusal', async ({
  page,
}) => {
  test.skip(
    tempAdmin.email === '' || tempAdmin.password === '' || demoteCommand === '',
    'Set E2E_TEMP_ADMIN_EMAIL, E2E_TEMP_ADMIN_PASSWORD and E2E_DEMOTE_COMMAND.',
  );
  await signInAt(page, '/', tempAdmin, '/admin');
  await expect(page.getByRole('heading', { level: 1, name: 'Overview' })).toBeVisible();
  // The account loses its role in the database; this tab's session and token stay as they were.
  execSync(demoteCommand, { stdio: 'ignore' });
  await sidebar(page).getByRole('link', { name: 'Rooms' }).click();
  await expect.poll(() => new URL(page.url()).pathname).toBe('/');
  await expect(page.getByRole('alert')).toContainText('Administrators only');
});

test.describe('at phone width', () => {
  test.use({ viewport: { width: 390, height: 844 }, isMobile: true, hasTouch: true, deviceScaleFactor: 2 });

  test('admin pages fit the screen, and the menu opens the sidebar', async ({ page }) => {
    await signInAt(page, '/', admin, '/admin');
    await expect(page.getByRole('heading', { level: 1, name: 'Overview' })).toBeVisible();
    expect(await fitsWidth(page)).toBe(true);
    const menu = page.getByRole('button', { name: 'Menu' });
    await expect(menu).toHaveAttribute('aria-expanded', 'false');
    await menu.click();
    await expect(menu).toHaveAttribute('aria-expanded', 'true');
    await sidebar(page).getByRole('link', { name: 'Rooms' }).click();
    await expect(menu).toHaveAttribute('aria-expanded', 'false');
    await expect(page.getByRole('heading', { level: 2, name: /^\d+ rooms?\b/ })).toBeVisible();
    expect(await fitsWidth(page)).toBe(true);
    await shot(page, 'admin-mobile-rooms');
    await page.getByRole('table').getByRole('link').first().click();
    await expect(page.getByRole('region', { name: 'Seats' })).toBeVisible();
    expect(await fitsWidth(page)).toBe(true);
    await menu.click();
    await sidebar(page).getByRole('link', { name: 'Reservations' }).click();
    await expect(page.getByRole('heading', { level: 1, name: 'Reservations' })).toBeVisible();
    expect(await fitsWidth(page)).toBe(true);
  });
});

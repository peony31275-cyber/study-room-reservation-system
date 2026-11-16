import { fireEvent, screen, waitFor, within } from '@testing-library/react';
import { http, HttpResponse } from 'msw';
import { beforeAll, beforeEach, describe, expect, it } from 'vitest';
import type { ReservationStatus } from '../../api/types';
import {
  addReservation,
  ADMIN,
  BASE,
  changeReservation,
  OTHER_STUDENT,
  problem,
  requests,
  reservationsInFake,
  ROOMS,
} from '../../test/fakeApi';
import { currentLocation, freezeTime, preloadAdminArea, renderApp } from '../../test/render';
import { server } from '../../test/server';

beforeAll(async () => {
  await preloadAdminArea();
});

function searches() {
  return requests.filter(
    (request) => request.method === 'GET' && request.url.pathname === '/api/v1/admin/reservations',
  );
}

function lastSearch(): Record<string, string[]> {
  const query: Record<string, string[]> = {};
  searches()
    .at(-1)
    ?.url.searchParams.forEach((value, key) => {
      (query[key] ??= []).push(value);
    });
  return query;
}

function row(id: number) {
  const cell = screen.getByRole('rowheader', { name: new RegExp(`^#${String(id)}\\b`) });
  const found = cell.closest('tr');
  if (found === null) {
    throw new Error(`No row for #${String(id)}`);
  }
  return found;
}

/** A reservation on Monday 16 November 2026 (PST, -08:00), from a local hour, for an hour. */
function at(hour: number, status: ReservationStatus = 'CONFIRMED', userId?: number) {
  const start = new Date(Date.UTC(2026, 10, 16, hour + 8)).toISOString().replace('.000Z', 'Z');
  const end = new Date(Date.UTC(2026, 10, 16, hour + 9)).toISOString().replace('.000Z', 'Z');
  return addReservation({
    startTime: start,
    endTime: end,
    status,
    ...(userId === undefined ? {} : { userId }),
    ...(status === 'CHECKED_IN' || status === 'COMPLETED' ? { checkedInAt: start } : {}),
    ...(status === 'CANCELLED' ? { cancelledAt: '2026-11-15T20:00:00Z', cancelledBy: 'OWNER' as const } : {}),
  });
}

beforeEach(() => {
  // Monday 16 November 2026, 09:00 in Los Angeles.
  freezeTime();
});

describe('the admin reservation list', () => {
  it('shows every student’s reservations, with their owners, latest first', async () => {
    const mine = at(10);
    const theirs = at(12, 'CONFIRMED', OTHER_STUDENT.id);
    renderApp('/admin/reservations', { as: 'admin' });
    expect(await screen.findByRole('heading', { level: 2, name: '2 reservations' })).toBeVisible();
    const rows = within(screen.getByRole('table'))
      .getAllByRole('rowheader')
      .map((cell) => cell.textContent);
    expect(rows).toEqual([
      `#${String(theirs.id)} Confirmed Jordan Lee`,
      `#${String(mine.id)} Confirmed Alex Morgan`,
    ]);
    expect(row(theirs.id)).toHaveTextContent('Mon, Nov 16');
    expect(row(theirs.id)).toHaveTextContent('12:00 PM – 1:00 PM PST');
    expect(row(theirs.id)).toHaveTextContent('Quiet Study 1 (Q01) Seat A1');
    expect(row(theirs.id)).toHaveTextContent('jordan.lee@example.test');
    expect(lastSearch()).toEqual({ page: ['0'], size: ['20'], sort: ['startTime,desc'] });
  });

  it('filters by status, room, seat and time on the server, with the filters in the URL', async () => {
    at(10);
    at(11, 'CHECKED_IN');
    const { user } = renderApp('/admin/reservations', { as: 'admin' });
    await screen.findByRole('heading', { level: 2, name: '2 reservations' });

    await user.click(screen.getByRole('checkbox', { name: 'Checked in' }));
    expect(await screen.findByRole('heading', { level: 2, name: '1 reservation' })).toBeVisible();
    expect(lastSearch().status).toEqual(['CHECKED_IN']);

    await user.selectOptions(await screen.findByRole('combobox', { name: 'Room' }), '1');
    await waitFor(() => {
      expect(lastSearch().roomId).toEqual(['1']);
    });
    const seat = screen.getByRole('combobox', { name: 'Seat' });
    await waitFor(() => {
      expect(within(seat).getAllByRole('option')).toHaveLength(7);
    });
    await user.selectOptions(seat, '101');
    await waitFor(() => {
      expect(lastSearch().seatId).toEqual(['101']);
    });

    await user.selectOptions(screen.getByRole('combobox', { name: 'When' }), 'upcoming');
    await waitFor(() => {
      expect(lastSearch().from).toEqual(['2026-11-16T09:00:00-08:00']);
    });
    expect(currentLocation()).toBe('/admin/reservations?status=CHECKED_IN&roomId=1&seatId=101&when=upcoming');

    await user.click(screen.getByRole('button', { name: 'Clear filters' }));
    expect(await screen.findByRole('heading', { level: 2, name: '2 reservations' })).toBeVisible();
    expect(currentLocation()).toBe('/admin/reservations');
  });

  it('narrows to one student, and back', async () => {
    at(10);
    const theirs = at(12, 'CONFIRMED', OTHER_STUDENT.id);
    const { user } = renderApp('/admin/reservations', { as: 'admin' });
    await screen.findByRole('heading', { level: 2, name: '2 reservations' });
    await user.click(within(row(theirs.id)).getByRole('button', { name: /^Details/ }));
    await user.click(screen.getByRole('button', { name: 'Show only Jordan Lee’s reservations' }));
    expect(await screen.findByRole('heading', { level: 2, name: '1 reservation' })).toBeVisible();
    expect(lastSearch().userId).toEqual([String(OTHER_STUDENT.id)]);
    expect(screen.getByText('Student: Jordan Lee')).toBeVisible();
    // Narrowed to them already, the details don't offer it again.
    expect(screen.queryByRole('button', { name: /^Show only/ })).not.toBeInTheDocument();
    await user.click(screen.getByRole('button', { name: 'Show every student’s reservations' }));
    expect(await screen.findByRole('heading', { level: 2, name: '2 reservations' })).toBeVisible();
  });

  it('refuses a date range that ends before it starts, without asking the server', async () => {
    renderApp('/admin/reservations?when=range&fromDate=2026-11-20&toDate=2026-11-19', { as: 'admin' });
    expect(await screen.findByRole('alert')).toHaveTextContent('The end date is before the start date.');
    expect(searches()).toHaveLength(0);
  });

  it('expands a row with everything the list returned, and why it can’t be cancelled', async () => {
    const checkedIn = at(9, 'CHECKED_IN');
    const cancelled = at(14, 'CANCELLED');
    const { user } = renderApp('/admin/reservations', { as: 'admin' });
    await screen.findByRole('heading', { level: 2, name: '2 reservations' });
    expect(within(row(checkedIn.id)).queryByRole('button', { name: /^Cancel/ })).not.toBeInTheDocument();

    const details = within(row(checkedIn.id)).getByRole('button', {
      name: `Details of reservation #${String(checkedIn.id)}`,
    });
    expect(details).toHaveAttribute('aria-expanded', 'false');
    await user.click(details);
    expect(details).toHaveAttribute('aria-expanded', 'true');
    const panel = document.getElementById(details.getAttribute('aria-controls') ?? '');
    expect(panel).toHaveTextContent('StudentAlex Morgan · alex.morgan@example.test · account #7');
    expect(panel).toHaveTextContent(
      'CancellationNot possible. The student has checked in and is using the seat. A checked-in reservation can’t be cancelled',
    );

    await user.click(within(row(cancelled.id)).getByRole('button', { name: /^Details/ }));
    expect(screen.getByText(/, by the student$/)).toBeVisible();
  });

  it('pages through a long list', async () => {
    for (let index = 0; index < 25; index += 1) {
      addReservation({
        startTime: new Date(Date.UTC(2026, 10, 1 + index, 18)).toISOString().replace('.000Z', 'Z'),
        endTime: new Date(Date.UTC(2026, 10, 1 + index, 19)).toISOString().replace('.000Z', 'Z'),
        status: 'COMPLETED',
        checkedInAt: new Date(Date.UTC(2026, 10, 1 + index, 18)).toISOString(),
      });
    }
    const { user } = renderApp('/admin/reservations', { as: 'admin' });
    expect(
      await screen.findByRole('heading', { level: 2, name: '25 reservations · showing 1–20' }),
    ).toBeVisible();
    await user.click(screen.getByRole('button', { name: 'Page 2' }));
    expect(
      await screen.findByRole('heading', { level: 2, name: '25 reservations · showing 21–25' }),
    ).toBeVisible();
    expect(lastSearch().page).toEqual(['1']);
  });

  it('explains a failure to load', async () => {
    server.use(http.get(`${BASE}/admin/reservations`, () => HttpResponse.error()));
    renderApp('/admin/reservations', { as: 'admin' });
    expect(await screen.findByRole('alert')).toHaveTextContent('Can’t reach the server');
  });
});

describe('cancelling as an administrator', () => {
  it('cancels a confirmed reservation with a reason the student will see', async () => {
    const reservation = at(13, 'CONFIRMED', OTHER_STUDENT.id);
    const { user } = renderApp('/admin/reservations', { as: 'admin' });
    await screen.findByRole('heading', { level: 2, name: '1 reservation' });
    await user.click(
      within(row(reservation.id)).getByRole('button', {
        name: `Cancel reservation #${String(reservation.id)}`,
      }),
    );
    const dialog = screen.getByRole('dialog', { name: `Cancel reservation #${String(reservation.id)}?` });
    expect(dialog).toHaveTextContent(
      'Jordan Lee’s reservation of seat A1 in Quiet Study 1 (Q01), Mon, Nov 16 · 1:00 PM – 2:00 PM PST.',
    );
    const reason = within(dialog).getByRole('textbox', { name: 'Reason for the student' });
    expect(reason).toHaveFocus();
    await user.type(reason, '  Room closed for maintenance ');
    await user.click(within(dialog).getByRole('button', { name: 'Cancel reservation' }));

    expect(await screen.findByText(`Reservation #${String(reservation.id)} cancelled`)).toBeVisible();
    const deletes = requests.filter((request) => request.method === 'DELETE');
    expect(deletes.map((request) => `${request.url.pathname}${request.url.search}`)).toEqual([
      `/api/v1/admin/reservations/${String(reservation.id)}?reason=Room+closed+for+maintenance`,
    ]);
    await waitFor(() => {
      expect(within(row(reservation.id)).getByText('Cancelled')).toBeVisible();
    });
    await user.click(within(row(reservation.id)).getByRole('button', { name: /^Details/ }));
    expect(
      screen.getByText(new RegExp(`by an administrator \\(account #${String(ADMIN.id)}\\)`)),
    ).toBeVisible();
    expect(screen.getByText('Room closed for maintenance')).toBeVisible();
  });

  it('sends no reason when none is given', async () => {
    const reservation = at(13);
    const { user } = renderApp('/admin/reservations', { as: 'admin' });
    await screen.findByRole('heading', { level: 2, name: '1 reservation' });
    await user.click(within(row(reservation.id)).getByRole('button', { name: /^Cancel/ }));
    await user.click(within(screen.getByRole('dialog')).getByRole('button', { name: 'Cancel reservation' }));
    await screen.findByText(`Reservation #${String(reservation.id)} cancelled`);
    expect(requests.find((request) => request.method === 'DELETE')?.url.search).toBe('');
  });

  it('checks the reason before sending: one line, at most 255 characters', async () => {
    const reservation = at(13);
    const { user } = renderApp('/admin/reservations', { as: 'admin' });
    await screen.findByRole('heading', { level: 2, name: '1 reservation' });
    await user.click(within(row(reservation.id)).getByRole('button', { name: /^Cancel/ }));
    const dialog = screen.getByRole('dialog');
    const reason = within(dialog).getByRole('textbox', { name: 'Reason for the student' });
    fireEvent.change(reason, { target: { value: 'x'.repeat(256) } });
    await user.click(within(dialog).getByRole('button', { name: 'Cancel reservation' }));
    expect(within(dialog).getByText('Use at most 255 characters (now 256).')).toBeVisible();
    fireEvent.change(reason, { target: { value: 'Tab\tinside' } });
    await user.click(within(dialog).getByRole('button', { name: 'Cancel reservation' }));
    expect(within(dialog).getByText('Use one line, without tabs or other control characters.')).toBeVisible();
    expect(requests.filter((request) => request.method === 'DELETE')).toHaveLength(0);
    await user.click(within(dialog).getByRole('button', { name: 'Keep it' }));
    expect(screen.queryByRole('dialog')).not.toBeInTheDocument();
  });

  it('shows the server’s refusal when the reservation changed meanwhile, and its current status', async () => {
    const reservation = at(9);
    const { user } = renderApp('/admin/reservations', { as: 'admin' });
    await screen.findByRole('heading', { level: 2, name: '1 reservation' });
    await user.click(within(row(reservation.id)).getByRole('button', { name: /^Cancel/ }));
    // The student checks in while the administrator types.
    changeReservation(reservation.id, { status: 'CHECKED_IN', checkedInAt: '2026-11-16T17:00:00Z' });
    const dialog = screen.getByRole('dialog');
    await user.click(within(dialog).getByRole('button', { name: 'Cancel reservation' }));
    const refusal = await within(dialog).findByRole('alert');
    expect(refusal).toHaveTextContent('Can’t be cancelled');
    expect(refusal).toHaveTextContent(
      'It isn’t confirmed any more, or it has ended, so nothing was cancelled.',
    );
    await user.click(within(dialog).getByRole('button', { name: 'Keep it' }));
    await waitFor(() => {
      expect(within(row(reservation.id)).getByText('Checked in')).toBeVisible();
    });
    expect(reservationsInFake()[0]?.status).toBe('CHECKED_IN');
  });

  it('isn’t offered for a confirmed reservation that has ended', async () => {
    const ended = addReservation({ startTime: '2026-11-16T15:00:00Z', endTime: '2026-11-16T16:00:00Z' });
    renderApp('/admin/reservations', { as: 'admin' });
    await screen.findByRole('heading', { level: 2, name: '1 reservation' });
    expect(within(row(ended.id)).queryByRole('button', { name: /^Cancel/ })).not.toBeInTheDocument();
  });

  it('refreshes the room’s availability for students after a cancellation', async () => {
    const reservation = at(13);
    const { user, queryClient } = renderApp('/admin/reservations', { as: 'admin' });
    queryClient.setQueryData(['rooms', 'availability', ROOMS[0]?.id ?? 1, 'a', 'b'], { stale: false });
    await screen.findByRole('heading', { level: 2, name: '1 reservation' });
    await user.click(within(row(reservation.id)).getByRole('button', { name: /^Cancel/ }));
    await user.click(within(screen.getByRole('dialog')).getByRole('button', { name: 'Cancel reservation' }));
    await screen.findByText(`Reservation #${String(reservation.id)} cancelled`);
    expect(queryClient.getQueryState(['rooms', 'availability', 1, 'a', 'b'])?.isInvalidated).toBe(true);
  });
});

describe('a problem with the server', () => {
  it('shows a 503 from the cancellation as a temporary failure', async () => {
    server.use(
      http.delete(`${BASE}/admin/reservations/:id`, () =>
        problem(503, 'TEMPORARILY_UNAVAILABLE', 'Try again.'),
      ),
    );
    const reservation = at(13);
    const { user } = renderApp('/admin/reservations', { as: 'admin' });
    await screen.findByRole('heading', { level: 2, name: '1 reservation' });
    await user.click(within(row(reservation.id)).getByRole('button', { name: /^Cancel/ }));
    const dialog = screen.getByRole('dialog');
    await user.click(within(dialog).getByRole('button', { name: 'Cancel reservation' }));
    expect(await within(dialog).findByRole('alert')).toHaveTextContent('Busy right now');
    expect(reservationsInFake()[0]?.status).toBe('CONFIRMED');
  });
});

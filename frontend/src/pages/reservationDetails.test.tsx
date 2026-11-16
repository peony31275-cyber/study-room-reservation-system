import { screen, waitFor, within } from '@testing-library/react';
import { http, HttpResponse } from 'msw';
import { beforeEach, describe, expect, it } from 'vitest';
import { addReservation, BASE, changeReservation, problem, requests } from '../test/fakeApi';
import { freezeTime, renderApp } from '../test/render';
import { server } from '../test/server';

/** Monday 16 November 2026 in Los Angeles (-08:00), at a local time such as "09:10". */
function today(time: string): string {
  const [hour = 0, minute = 0] = time.split(':').map(Number);
  return new Date(Date.UTC(2026, 10, 16, hour + 8, minute)).toISOString().replace('.000Z', 'Z');
}

function reservationAt(start: string, end: string) {
  return addReservation({ startTime: today(start), endTime: today(end) });
}

function changes(kind: 'cancel' | 'check-in') {
  return requests.filter((request) =>
    kind === 'cancel' ? request.method === 'DELETE' : request.url.pathname.endsWith('/check-in'),
  );
}

function section(name: string) {
  return screen.getByRole('region', { name });
}

beforeEach(() => {
  // Monday 16 November 2026, 09:00 in Los Angeles.
  freezeTime();
});

describe('a reservation’s page', () => {
  it('shows when, where and which seat, in library time', async () => {
    const reservation = addReservation({
      startTime: '2026-11-17T22:00:00Z',
      endTime: '2026-11-18T00:00:00Z',
    });
    renderApp(`/reservations/${String(reservation.id)}`);
    expect(await screen.findByRole('heading', { level: 1, name: 'Seat A1 · Quiet Study 1' })).toBeVisible();
    const details = section('Details');
    expect(details).toHaveTextContent('DateTuesday, November 17, 2026');
    expect(details).toHaveTextContent('Time2:00 PM – 4:00 PM PST');
    expect(details).toHaveTextContent('Length2 hours');
    expect(details).toHaveTextContent('Floor 1');
    expect(details).toHaveTextContent('BookedNov 15, 2026, 10:00 AM PST');
    expect(details).toHaveTextContent(`Reference#${String(reservation.id)}`);
    expect(within(details).getByRole('link', { name: 'Quiet Study 1 (Q01)' })).toHaveAttribute(
      'href',
      '/rooms/1',
    );
    expect(screen.getByText('Confirmed')).toBeVisible();
    expect(document.title).toBe('Seat A1 · Study Rooms');
  });

  it('says so for a reservation that doesn’t exist or isn’t the student’s', async () => {
    renderApp('/reservations/999');
    expect(await screen.findByRole('heading', { level: 1, name: 'Reservation not found' })).toBeVisible();
  });

  it('shows who cancelled, and why, and offers nothing more', async () => {
    const reservation = addReservation({
      startTime: today('11:00'),
      endTime: today('12:00'),
      status: 'CANCELLED',
      cancelledAt: '2026-11-16T16:30:00Z',
      cancelledBy: 'ADMINISTRATOR',
      cancellationReason: 'Room closed for maintenance',
    });
    renderApp(`/reservations/${String(reservation.id)}`);
    const details = await screen.findByRole('region', { name: 'Details' });
    expect(details).toHaveTextContent('CancelledNov 16, 2026, 8:30 AM PST, by the library');
    expect(details).toHaveTextContent('ReasonRoom closed for maintenance');
    expect(section('What you can do')).toHaveTextContent('Nothing more can be changed.');
    expect(screen.queryByRole('button', { name: /Cancel reservation|Check in/ })).not.toBeInTheDocument();
  });
});

describe('cancelling', () => {
  it('explains the deadline, asks first, and cancels', async () => {
    const reservation = reservationAt('14:00', '15:00');
    const { user } = renderApp(`/reservations/${String(reservation.id)}`);
    await screen.findByRole('heading', { level: 1 });
    const cancel = section('Cancel');
    expect(cancel).toHaveTextContent('You can cancel until 1:45 PM, 15 minutes before the start.');

    await user.click(within(cancel).getByRole('button', { name: 'Cancel reservation' }));
    const dialog = screen.getByRole('dialog', { name: 'Cancel this reservation?' });
    expect(dialog).toHaveTextContent('Seat A1 in Quiet Study 1, Mon, Nov 16 · 2:00 PM – 3:00 PM PST.');
    // The safe choice has the focus.
    expect(within(dialog).getByRole('button', { name: 'Keep it' })).toHaveFocus();
    await user.click(within(dialog).getByRole('button', { name: 'Yes, cancel it' }));

    expect(await screen.findByText('Reservation cancelled')).toBeVisible();
    expect(changes('cancel').map((request) => request.url.pathname)).toEqual([
      `/api/v1/reservations/${String(reservation.id)}`,
    ]);
    expect(screen.getByRole('heading', { level: 1 }).parentElement).toHaveTextContent('Cancelled');
    expect(section('Details')).toHaveTextContent('CancelledNov 16, 2026, 9:00 AM PST, by you');
    expect(screen.queryByRole('button', { name: 'Cancel reservation' })).not.toBeInTheDocument();
  });

  it('keeps the reservation when the dialog is dismissed with Escape or “Keep it”', async () => {
    const reservation = reservationAt('14:00', '15:00');
    const { user } = renderApp(`/reservations/${String(reservation.id)}`);
    const open = await screen.findByRole('button', { name: 'Cancel reservation' });
    await user.click(open);
    await user.keyboard('{Escape}');
    expect(screen.queryByRole('dialog')).not.toBeInTheDocument();
    expect(open).toHaveFocus();
    await user.click(open);
    // Tab stays inside the dialog.
    await user.tab();
    expect(screen.getByRole('button', { name: 'Yes, cancel it' })).toHaveFocus();
    await user.tab();
    expect(screen.getByRole('button', { name: 'Keep it' })).toHaveFocus();
    await user.click(screen.getByRole('button', { name: 'Keep it' }));
    expect(screen.queryByRole('dialog')).not.toBeInTheDocument();
    expect(changes('cancel')).toHaveLength(0);
  });

  it('isn’t offered within 15 minutes of the start, and says why', async () => {
    const reservation = reservationAt('09:10', '10:10');
    renderApp(`/reservations/${String(reservation.id)}`);
    await screen.findByRole('heading', { level: 1 });
    expect(section('Cancel')).toHaveTextContent(
      'Cancellation closed at 8:55 AM, 15 minutes before the start.',
    );
    expect(screen.queryByRole('button', { name: 'Cancel reservation' })).not.toBeInTheDocument();
  });

  it('shows the server’s refusal, and the reservation as it is now, when it changed meanwhile', async () => {
    const reservation = reservationAt('14:00', '15:00');
    const { user } = renderApp(`/reservations/${String(reservation.id)}`);
    await screen.findByRole('button', { name: 'Cancel reservation' });
    // The library cancels it from the admin side while this page is open.
    changeReservation(reservation.id, {
      status: 'CANCELLED',
      cancelledAt: '2026-11-16T16:59:00Z',
      cancelledBy: 'ADMINISTRATOR',
      cancellationReason: 'Fire drill',
    });
    await user.click(screen.getByRole('button', { name: 'Cancel reservation' }));
    await user.click(screen.getByRole('button', { name: 'Yes, cancel it' }));
    const alert = await screen.findByRole('alert');
    expect(alert).toHaveTextContent('Can’t be cancelled');
    await waitFor(() => {
      expect(section('Details')).toHaveTextContent('ReasonFire drill');
    });
    expect(screen.getByRole('heading', { level: 1 }).parentElement).toHaveTextContent('Cancelled');
    // The refusal stays on screen with the reloaded reservation.
    expect(alert).toBeVisible();
    expect(section('What you can do')).toHaveTextContent('This reservation is cancelled.');
  });

  it('explains a cancellation the server says is too late', async () => {
    server.use(
      http.delete(`${BASE}/reservations/:id`, () =>
        problem(409, 'CANCELLATION_DEADLINE_PASSED', 'The cancellation deadline has passed.'),
      ),
    );
    const reservation = reservationAt('14:00', '15:00');
    const { user } = renderApp(`/reservations/${String(reservation.id)}`);
    await user.click(await screen.findByRole('button', { name: 'Cancel reservation' }));
    await user.click(screen.getByRole('button', { name: 'Yes, cancel it' }));
    const alert = await screen.findByRole('alert');
    expect(alert).toHaveTextContent('Too late to cancel');
    expect(alert).toHaveTextContent('Cancellations close 15 minutes before the start.');
  });

  it('doesn’t claim nothing changed when the answer is lost, and shows the reservation as it is now', async () => {
    const reservation = reservationAt('14:00', '15:00');
    // The server cancels it, but its answer never arrives.
    server.use(
      http.delete(`${BASE}/reservations/:id`, ({ params }) => {
        changeReservation(Number(params.id), {
          status: 'CANCELLED',
          cancelledAt: '2026-11-16T17:00:00Z',
          cancelledBy: 'OWNER',
        });
        return HttpResponse.error();
      }),
    );
    const { user } = renderApp(`/reservations/${String(reservation.id)}`);
    await user.click(await screen.findByRole('button', { name: 'Cancel reservation' }));
    await user.click(screen.getByRole('button', { name: 'Yes, cancel it' }));
    const alert = await screen.findByRole('alert');
    expect(alert).toHaveTextContent('Can’t reach the server');
    expect(alert).toHaveTextContent('check whether it was saved');
    expect(alert).not.toHaveTextContent(/nothing was changed/i);
    // The reservation is read again, and shows what the server did.
    await waitFor(() => {
      expect(screen.getByRole('heading', { level: 1 }).parentElement).toHaveTextContent('Cancelled');
    });
    expect(section('Details')).toHaveTextContent('CancelledNov 16, 2026, 9:00 AM PST, by you');
  });
});

describe('checking in', () => {
  it('isn’t possible before the window opens, and says when it will', async () => {
    const reservation = reservationAt('10:00', '11:00');
    renderApp(`/reservations/${String(reservation.id)}`);
    await screen.findByRole('heading', { level: 1 });
    expect(section('Check in')).toHaveTextContent('Check-in opens at 9:45 AM, 15 minutes before the start.');
    expect(screen.queryByRole('button', { name: 'Check in now' })).not.toBeInTheDocument();
  });

  it('is offered while the window is open, never done automatically, and done on request', async () => {
    const reservation = reservationAt('09:10', '10:10');
    const { user } = renderApp(`/reservations/${String(reservation.id)}`);
    await screen.findByRole('heading', { level: 1 });
    expect(section('Check in')).toHaveTextContent('Check-in is open until 9:25 AM.');
    expect(changes('check-in')).toHaveLength(0);

    await user.click(screen.getByRole('button', { name: 'Check in now' }));
    const done = await screen.findByText('Checked in', { selector: 'p' });
    expect(done.parentElement).toHaveTextContent('Seat A1 is yours until 10:10 AM.');
    expect(changes('check-in')).toHaveLength(1);
    await waitFor(() => {
      expect(section('Details')).toHaveTextContent('Checked inNov 16, 2026, 9:00 AM PST');
    });
    expect(screen.queryByRole('button', { name: 'Check in now' })).not.toBeInTheDocument();
  });

  it('opens exactly 15 minutes before the start', async () => {
    freezeTime('2026-11-16T17:45:00Z'); // 09:45
    const reservation = reservationAt('10:00', '11:00');
    renderApp(`/reservations/${String(reservation.id)}`);
    expect(await screen.findByRole('button', { name: 'Check in now' })).toBeEnabled();
  });

  it('closes 15 minutes after the start', async () => {
    const reservation = reservationAt('08:30', '09:30');
    renderApp(`/reservations/${String(reservation.id)}`);
    await screen.findByRole('heading', { level: 1 });
    expect(section('Check in')).toHaveTextContent('Check-in closed at 8:45 AM.');
    expect(screen.queryByRole('button', { name: 'Check in now' })).not.toBeInTheDocument();
  });

  it('shows the server’s answer when the reservation changed meanwhile, and its current state', async () => {
    const reservation = reservationAt('09:00', '10:00');
    const { user } = renderApp(`/reservations/${String(reservation.id)}`);
    await screen.findByRole('button', { name: 'Check in now' });
    changeReservation(reservation.id, { status: 'CHECKED_IN', checkedInAt: '2026-11-16T16:58:00Z' });
    await user.click(screen.getByRole('button', { name: 'Check in now' }));
    expect(await screen.findByRole('alert')).toHaveTextContent('Can’t check in');
    await waitFor(() => {
      expect(section('Details')).toHaveTextContent('Checked inNov 16, 2026, 8:58 AM PST');
    });
    expect(screen.queryByRole('button', { name: 'Check in now' })).not.toBeInTheDocument();
  });

  it('shows the server’s own words for a check-in it finds too early', async () => {
    server.use(
      http.post(`${BASE}/reservations/:id/check-in`, () =>
        problem(409, 'CHECK_IN_TOO_EARLY', 'Check-in opens at 2026-11-16T09:45-08:00.'),
      ),
    );
    const reservation = reservationAt('09:00', '10:00');
    const { user } = renderApp(`/reservations/${String(reservation.id)}`);
    await user.click(await screen.findByRole('button', { name: 'Check in now' }));
    const alert = await screen.findByRole('alert');
    expect(alert).toHaveTextContent('Check-in isn’t open yet');
    expect(alert).toHaveTextContent('Check-in opens at 2026-11-16T09:45-08:00.');
  });
});

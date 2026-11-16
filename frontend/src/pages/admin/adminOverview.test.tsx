import { screen, within } from '@testing-library/react';
import { http, HttpResponse } from 'msw';
import { beforeAll, beforeEach, describe, expect, it } from 'vitest';
import type { AdminRoomSummary } from '../../api/admin';
import {
  addReservation,
  BASE,
  changeRoomElsewhere,
  changeSeatElsewhere,
  OTHER_STUDENT,
  problem,
  requests,
} from '../../test/fakeApi';
import { freezeTime, preloadAdminArea, renderApp } from '../../test/render';
import { server } from '../../test/server';

beforeAll(async () => {
  await preloadAdminArea();
});

function card(name: string) {
  return screen.getByRole('region', { name });
}

beforeEach(() => {
  // Monday 16 November 2026, 09:00 in Los Angeles.
  freezeTime();
});

describe('the admin overview', () => {
  it('counts rooms, seats and reservations from the admin API', async () => {
    changeRoomElsewhere(3, { active: false });
    changeSeatElsewhere(101, { active: false });
    addReservation({ startTime: '2026-11-16T18:00:00Z', endTime: '2026-11-16T19:00:00Z' }); // today, confirmed
    addReservation({
      startTime: '2026-11-16T16:00:00Z',
      endTime: '2026-11-16T18:00:00Z',
      status: 'CHECKED_IN',
      checkedInAt: '2026-11-16T16:00:00Z',
    });
    addReservation({
      startTime: '2026-11-17T18:00:00Z',
      endTime: '2026-11-17T19:00:00Z',
      userId: OTHER_STUDENT.id,
    });
    addReservation({
      startTime: '2026-11-13T18:00:00Z',
      endTime: '2026-11-13T19:00:00Z',
      status: 'COMPLETED',
      checkedInAt: '2026-11-13T18:00:00Z',
    });
    addReservation({
      startTime: '2026-11-16T20:00:00Z',
      endTime: '2026-11-16T21:00:00Z',
      status: 'CANCELLED',
      cancelledAt: '2026-11-15T20:00:00Z',
      cancelledBy: 'OWNER',
    });
    addReservation({ startTime: '2026-11-14T18:00:00Z', endTime: '2026-11-14T19:00:00Z', status: 'NO_SHOW' });
    renderApp('/admin', { as: 'admin' });
    await screen.findByRole('heading', { level: 1, name: 'Overview' });

    expect(await within(card('Rooms')).findByText('3')).toBeVisible();
    expect(card('Rooms')).toHaveTextContent('2 active, open to students · 1 inactive');
    // 12 seats, one retired; Computer Lab's 2 seats are in service but the room is inactive.
    expect(await within(card('Seats in service')).findByText('11')).toBeVisible();
    expect(card('Seats in service')).toHaveTextContent('1 retired · 9 in active rooms, bookable by students');
    expect(await within(card('Reservations in effect')).findByText('3')).toBeVisible();
    expect(await within(card('Reservations today')).findByText('2')).toBeVisible();

    const byStatus = card('Reservations by status');
    expect(await within(byStatus).findByText(/6 in all/)).toBeVisible();
    const rows = within(byStatus)
      .getAllByRole('listitem')
      .map((item) => item.textContent);
    expect(rows).toEqual([
      'Confirmed2 confirmed',
      'Checked in1 checked in',
      'Completed1 completed',
      'Cancelled1 cancelled',
      'No-show1 no-show',
    ]);

    // Counts are one-row searches read for their totals: nothing is fetched just to be counted.
    const counts = requests.filter(
      (request) =>
        request.url.pathname === '/api/v1/admin/reservations' && request.url.searchParams.get('size') === '1',
    );
    expect(counts).toHaveLength(7);
    const inEffect = counts.find((request) => request.url.searchParams.getAll('status').length === 2);
    expect(inEffect?.url.searchParams.get('from')).toBe('2026-11-16T09:00:00-08:00');
    const today = counts.find((request) => request.url.searchParams.getAll('status').length === 4);
    expect(today?.url.searchParams.get('from')).toBe('2026-11-16T00:00:00-08:00');
    expect(today?.url.searchParams.get('to')).toBe('2026-11-17T00:00:00-08:00');
  });

  it('says a number is unavailable rather than guess it', async () => {
    server.use(http.get(`${BASE}/admin/rooms`, () => problem(500, 'INTERNAL_SERVER_ERROR', 'Boom')));
    renderApp('/admin', { as: 'admin' });
    await screen.findByRole('heading', { level: 1, name: 'Overview' });
    expect(await within(card('Rooms')).findByText('Unavailable')).toBeVisible();
    expect(await within(card('Seats in service')).findByText('Unavailable')).toBeVisible();
    // The reservation counts don't depend on it.
    expect(await within(card('Reservations in effect')).findByText('0')).toBeVisible();
  });

  it('won’t total the seats of more rooms than it reads', async () => {
    const room = (index: number): AdminRoomSummary => ({
      id: index + 1,
      code: `R${String(index + 1)}`,
      name: `Room ${String(index + 1)}`,
      floor: 1,
      roomType: 'QUIET',
      openingHours: { opensAt: '08:00:00', closesAt: '22:00:00' },
      amenities: [],
      active: true,
      totalSeats: 4,
      activeSeats: 4,
      version: 0,
      updatedAt: '2026-11-01T16:00:00Z',
    });
    server.use(
      http.get(`${BASE}/admin/rooms`, ({ request }) => {
        const url = new URL(request.url);
        const size = Number(url.searchParams.get('size'));
        const pageNumber = Number(url.searchParams.get('page'));
        const total = 1_050;
        return HttpResponse.json({
          content: Array.from({ length: Math.min(size, total - pageNumber * size) }, (_, index) =>
            room(pageNumber * size + index),
          ),
          page: pageNumber,
          size,
          totalElements: url.searchParams.has('active') ? 525 : total,
          totalPages: Math.ceil(total / size),
        });
      }),
    );
    renderApp('/admin', { as: 'admin' });
    await screen.findByRole('heading', { level: 1, name: 'Overview' });
    expect(await within(card('Seats in service')).findByText('Unavailable')).toBeVisible();
    expect(card('Seats in service')).toHaveTextContent('Too many rooms (1050) to total here.');
    expect(await within(card('Rooms')).findByText('1,050')).toBeVisible();
  });

  it('links to the pages behind each number', async () => {
    renderApp('/admin', { as: 'admin' });
    await screen.findByRole('heading', { level: 1, name: 'Overview' });
    await within(card('Rooms')).findByText('3');
    expect(within(card('Rooms')).getByRole('link', { name: 'Inactive rooms' })).toHaveAttribute(
      'href',
      '/admin/rooms?status=inactive',
    );
    expect(within(card('Reservations in effect')).getByRole('link', { name: 'View them' })).toHaveAttribute(
      'href',
      '/admin/reservations?status=CONFIRMED&status=CHECKED_IN&when=upcoming',
    );
    expect(screen.getByRole('link', { name: 'Add a room' })).toHaveAttribute('href', '/admin/rooms/new');
  });
});

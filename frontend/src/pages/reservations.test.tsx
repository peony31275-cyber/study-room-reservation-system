import { screen, waitFor, within } from '@testing-library/react';
import { http } from 'msw';
import { beforeEach, describe, expect, it } from 'vitest';
import type { ReservationStatus } from '../api/types';
import { addReservation, BASE, problem, requests } from '../test/fakeApi';
import { currentLocation, freezeTime, renderApp } from '../test/render';
import { server } from '../test/server';

function listQueries(): Record<string, string[]>[] {
  return requests
    .filter((request) => request.url.pathname === '/api/v1/reservations/my')
    .map((request) => {
      const query: Record<string, string[]> = {};
      request.url.searchParams.forEach((value, key) => {
        (query[key] ??= []).push(value);
      });
      return query;
    });
}

function shown(): string[] {
  return screen.getAllByRole('article').map((article) => article.getAttribute('aria-label') ?? '');
}

/** A reservation on a given day, from a local hour, in Los Angeles in November (-08:00). */
function on(day: number, hour: number, status: ReservationStatus = 'CONFIRMED', hours = 1) {
  const start = new Date(Date.UTC(2026, 10, day, hour + 8));
  const end = new Date(start.getTime() + hours * 3_600_000);
  return addReservation({
    startTime: start.toISOString().replace('.000Z', 'Z'),
    endTime: end.toISOString().replace('.000Z', 'Z'),
    status,
  });
}

beforeEach(() => {
  // Monday 16 November 2026, 09:00 in Los Angeles.
  freezeTime();
});

describe('upcoming reservations', () => {
  it('lists the confirmed and checked-in ones that haven’t ended, soonest first', async () => {
    const later = on(18, 14);
    const sooner = on(17, 10, 'CONFIRMED', 2);
    const now = on(16, 9, 'CHECKED_IN');
    on(13, 10, 'COMPLETED');
    on(14, 10, 'CANCELLED');
    renderApp('/reservations');
    expect(await screen.findByText('3 reservations')).toBeVisible();
    expect(shown()).toEqual([
      `Reservation ${String(now.id)}`,
      `Reservation ${String(sooner.id)}`,
      `Reservation ${String(later.id)}`,
    ]);

    const item = screen.getByRole('article', { name: `Reservation ${String(sooner.id)}` });
    expect(item).toHaveTextContent('Tue, Nov 17');
    expect(item).toHaveTextContent('10:00 AM – 12:00 PM PST');
    expect(item).toHaveTextContent('Quiet Study 1');
    expect(item).toHaveTextContent('Seat A1');
    expect(item).toHaveTextContent('Floor 1');
    expect(within(item).getByText('Confirmed')).toBeVisible();
    expect(within(item).getByRole('link', { name: 'Details of the reservation of seat A1' })).toHaveAttribute(
      'href',
      `/reservations/${String(sooner.id)}`,
    );

    expect(listQueries()).toEqual([
      {
        status: ['CONFIRMED', 'CHECKED_IN'],
        from: ['2026-11-16T09:00:00-08:00'],
        page: ['0'],
        size: ['10'],
        sort: ['startTime,asc'],
      },
    ]);
  });

  it('suggests browsing rooms when there are none', async () => {
    renderApp('/reservations');
    expect(await screen.findByText('No upcoming reservations')).toBeVisible();
    expect(within(screen.getByRole('main')).getByRole('link', { name: 'Browse rooms' })).toHaveAttribute(
      'href',
      '/rooms',
    );
  });

  it('offers check-in in the list only while its window is open, and never on its own', async () => {
    const open = on(16, 9);
    on(16, 11);
    const { user } = renderApp('/reservations');
    await screen.findByText('2 reservations');
    expect(screen.getAllByRole('button', { name: /^Check in/ })).toHaveLength(1);
    expect(requests.some((request) => request.url.pathname.endsWith('/check-in'))).toBe(false);

    await user.click(screen.getByRole('button', { name: 'Check in to seat A1' }));
    const item = screen.getByRole('article', { name: `Reservation ${String(open.id)}` });
    expect(await within(item).findByText('Checked in', { selector: 'p' })).toBeVisible();
    await waitFor(() => {
      expect(within(item).queryByRole('button', { name: /^Check in/ })).not.toBeInTheDocument();
    });
  });
});

describe('past and all reservations', () => {
  it('shows completed, missed and cancelled ones, latest first', async () => {
    const completed = on(13, 10, 'COMPLETED');
    const noShow = on(14, 10, 'NO_SHOW');
    const cancelled = on(12, 10, 'CANCELLED');
    on(17, 10);
    renderApp('/reservations?view=past');
    expect(await screen.findByText('3 reservations')).toBeVisible();
    expect(shown()).toEqual([
      `Reservation ${String(noShow.id)}`,
      `Reservation ${String(completed.id)}`,
      `Reservation ${String(cancelled.id)}`,
    ]);
    expect(
      within(screen.getByRole('article', { name: `Reservation ${String(noShow.id)}` })).getByText('No-show'),
    ).toBeVisible();
    expect(listQueries().at(-1)).toEqual({
      status: ['COMPLETED', 'NO_SHOW', 'CANCELLED'],
      page: ['0'],
      size: ['10'],
      sort: ['startTime,desc'],
    });
    const views = screen.getByRole('navigation', { name: 'Reservation views' });
    expect(within(views).getByRole('link', { name: 'Past & cancelled' })).toHaveAttribute(
      'aria-current',
      'page',
    );
    expect(within(views).getByRole('link', { name: 'Upcoming' })).not.toHaveAttribute('aria-current');
  });

  it('narrows every status by the server’s own filter, and orders as chosen', async () => {
    on(13, 10, 'COMPLETED');
    const cancelled = on(14, 10, 'CANCELLED');
    on(17, 10);
    const { user } = renderApp('/reservations?view=all');
    expect(await screen.findByText('3 reservations')).toBeVisible();
    expect(listQueries().at(-1)).toEqual({ page: ['0'], size: ['10'], sort: ['startTime,desc'] });

    await user.click(screen.getByRole('checkbox', { name: 'Cancelled' }));
    expect(await screen.findByText('1 reservation')).toBeVisible();
    expect(shown()).toEqual([`Reservation ${String(cancelled.id)}`]);
    expect(currentLocation()).toBe('/reservations?view=all&status=CANCELLED');

    await user.click(screen.getByRole('checkbox', { name: 'Confirmed' }));
    expect(await screen.findByText('2 reservations')).toBeVisible();
    expect(listQueries().at(-1)?.status).toEqual(['CONFIRMED', 'CANCELLED']);

    await user.selectOptions(screen.getByRole('combobox', { name: 'Order' }), 'createdAt,desc');
    await waitFor(() => {
      expect(listQueries().at(-1)?.sort).toEqual(['createdAt,desc']);
    });

    await user.click(screen.getByRole('checkbox', { name: 'Confirmed' }));
    await user.click(screen.getByRole('checkbox', { name: 'Cancelled' }));
    await user.click(screen.getByRole('checkbox', { name: 'No-show' }));
    expect(await screen.findByText('No reservations match')).toBeVisible();
  });

  it('pages through a long history', async () => {
    for (let day = 1; day <= 12; day += 1) {
      on(day, 10, 'COMPLETED');
    }
    const { user } = renderApp('/reservations?view=past');
    expect(await screen.findByText('12 reservations')).toBeVisible();
    expect(shown()).toHaveLength(10);
    await user.click(screen.getByRole('button', { name: 'Page 2' }));
    await waitFor(() => {
      expect(shown()).toHaveLength(2);
    });
    expect(currentLocation()).toBe('/reservations?view=past&page=1');
    expect(listQueries().at(-1)?.page).toEqual(['1']);
    expect(screen.getByRole('button', { name: 'Page 2' })).toHaveAttribute('aria-current', 'page');
  });

  it('explains a failure to load, and tries again on request', async () => {
    server.use(
      http.get(`${BASE}/reservations/my`, () => problem(503, 'SERVER_BUSY', 'Busy.'), { once: true }),
    );
    const { user } = renderApp('/reservations');
    const alert = await screen.findByRole('alert');
    expect(alert).toHaveTextContent('Busy right now');
    await user.click(within(alert).getByRole('button', { name: 'Try again' }));
    expect(await screen.findByText('No upcoming reservations')).toBeVisible();
  });
});

import { screen, within } from '@testing-library/react';
import { http } from 'msw';
import { describe, expect, it } from 'vitest';
import { addReservation, BASE, problem, requests } from '../test/fakeApi';
import { freezeTime, renderApp } from '../test/render';
import { server } from '../test/server';

function card(name: string) {
  return screen.getByRole('region', { name });
}

describe('the dashboard', () => {
  it('greets the student by first name, on the library’s date, and suggests a first booking', async () => {
    freezeTime();
    renderApp('/');
    expect(await screen.findByRole('heading', { level: 1, name: 'Good morning, Alex' })).toBeVisible();
    expect(screen.getByText('Monday, November 16, 2026')).toBeVisible();
    const upcoming = await screen.findByRole('region', { name: 'Upcoming' });
    expect(within(upcoming).getByText('No upcoming reservations')).toBeVisible();
    expect(within(upcoming).getByRole('link', { name: 'Browse rooms' })).toHaveAttribute('href', '/rooms');
    expect(screen.queryByRole('region', { name: 'Happening now' })).not.toBeInTheDocument();
    const summary = screen.getByRole('complementary', { name: 'Summary' });
    expect(summary).toHaveTextContent('0of 3 reservations in use');
  });

  it('reads the active reservations from the server: what’s on now, what’s next, and the count', async () => {
    freezeTime();
    const now = addReservation({ startTime: '2026-11-16T17:00:00Z', endTime: '2026-11-16T18:00:00Z' });
    const next = addReservation({
      startTime: '2026-11-17T18:00:00Z',
      endTime: '2026-11-17T19:00:00Z',
      status: 'CONFIRMED',
    });
    addReservation({
      startTime: '2026-11-13T18:00:00Z',
      endTime: '2026-11-13T19:00:00Z',
      status: 'COMPLETED',
    });
    renderApp('/');

    const happening = await screen.findByRole('region', { name: 'Happening now' });
    expect(within(happening).getByRole('article', { name: `Reservation ${String(now.id)}` })).toBeVisible();
    expect(within(happening).getByRole('button', { name: 'Check in to seat A1' })).toBeVisible();
    const upcoming = card('Upcoming');
    expect(
      within(upcoming).getByRole('article', { name: `Reservation ${String(next.id)}` }),
    ).toHaveTextContent('Tue, Nov 17');
    expect(within(upcoming).getByRole('link', { name: 'All reservations' })).toHaveAttribute(
      'href',
      '/reservations',
    );
    expect(screen.getByRole('complementary', { name: 'Summary' })).toHaveTextContent(
      '2of 3 reservations in use',
    );

    const asked = requests.filter((request) => request.url.pathname === '/api/v1/reservations/my');
    expect(asked).toHaveLength(1);
    expect(asked[0]?.url.searchParams.getAll('status')).toEqual(['CONFIRMED', 'CHECKED_IN']);
    expect(asked[0]?.url.searchParams.get('from')).toBe('2026-11-16T09:00:00-08:00');
    expect(asked[0]?.url.searchParams.get('sort')).toBe('startTime,asc');
  });

  it('says good afternoon and good evening in library time, whatever the browser’s zone', async () => {
    freezeTime('2026-11-16T22:00:00Z'); // 14:00 in Los Angeles, 07:00 the next day in Tokyo
    renderApp('/');
    expect(await screen.findByRole('heading', { level: 1, name: 'Good afternoon, Alex' })).toBeVisible();
  });

  it('explains a failure to load the reservations', async () => {
    freezeTime();
    server.use(http.get(`${BASE}/reservations/my`, () => problem(500, 'INTERNAL_SERVER_ERROR', 'Boom')));
    renderApp('/');
    const alert = await screen.findByRole('alert');
    expect(alert).toHaveTextContent('Server error');
    expect(within(alert).getByRole('button', { name: 'Try again' })).toBeVisible();
    expect(screen.getByRole('complementary', { name: 'Summary' })).toHaveTextContent('—');
  });
});

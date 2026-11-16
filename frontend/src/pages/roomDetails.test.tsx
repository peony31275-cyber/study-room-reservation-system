import { act, fireEvent, screen, waitFor, within } from '@testing-library/react';
import { http, HttpResponse } from 'msw';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import { addReservation, BASE, problem, requests, ROOMS } from '../test/fakeApi';
import { currentLocation, freezeTime, renderApp } from '../test/render';
import { server } from '../test/server';

function availabilityRequests() {
  return requests.filter((request) => /^\/api\/v1\/rooms\/\d+\/availability$/.test(request.url.pathname));
}

function lastAvailabilityInterval() {
  const url = availabilityRequests().at(-1)?.url;
  return { start: url?.searchParams.get('startTime'), end: url?.searchParams.get('endTime') };
}

function bookingRequests() {
  return requests.filter(
    (request) => request.method === 'POST' && request.url.pathname === '/api/v1/reservations',
  );
}

function seat(label: string) {
  return screen.getByRole('button', { name: new RegExp(`^${label},`) });
}

const quietStudy = ROOMS[0];
const seatA1 = quietStudy?.seats[0];

async function seatsShown(description: string) {
  expect(await screen.findByText(description)).toBeVisible();
}

beforeEach(() => {
  // Monday 16 November 2026, 09:00 in Los Angeles.
  freezeTime();
});

describe('a room’s page', () => {
  it('shows the room’s details, amenities and seats, row by row', async () => {
    renderApp('/rooms/1');
    expect(await screen.findByRole('heading', { level: 1, name: 'Quiet Study 1' })).toBeVisible();
    const header = screen.getByRole('heading', { level: 1 }).parentElement;
    expect(header).toHaveTextContent('Quiet study');
    expect(header).toHaveTextContent('Q01');
    expect(header).toHaveTextContent('Floor 1');
    expect(header).toHaveTextContent('6 seats');
    expect(header).toHaveTextContent('Open 8:00 AM – 10:00 PM');
    expect(screen.getByText('Silent study.')).toBeVisible();
    expect(screen.getByRole('list', { name: 'Amenities' })).toHaveTextContent('Whiteboard');

    await seatsShown('6 of 6 free for this time');
    const rowA = screen.getByRole('group', { name: 'Row A' });
    expect(
      within(rowA)
        .getAllByRole('button')
        .map((button) => button.textContent),
    ).toEqual(['A1, free, power outlet, by a window', 'A2, free', 'A3, free, power outlet', 'A10, free']);
    expect(within(screen.getByRole('group', { name: 'Row B' })).getAllByRole('button')).toHaveLength(2);
    expect(document.title).toBe('Quiet Study 1 · Study Rooms');
  });

  it('asks for the free seats of the first bookable hour, with the library’s offset', async () => {
    renderApp('/rooms/1');
    await seatsShown('6 of 6 free for this time');
    expect(screen.getByRole('combobox', { name: 'Date' })).toHaveDisplayValue('Today');
    expect(screen.getByRole('combobox', { name: 'Start' })).toHaveDisplayValue('9:00 AM');
    expect(screen.getByRole('combobox', { name: 'Length' })).toHaveDisplayValue('1 hour · until 10:00 AM');
    expect(availabilityRequests()).toHaveLength(1);
    expect(lastAvailabilityInterval()).toEqual({
      start: '2026-11-16T09:00:00-08:00',
      end: '2026-11-16T10:00:00-08:00',
    });
    expect(screen.getByText(/All times are library time \(PST\)/)).toBeVisible();
  });

  it('shows seats taken for the chosen time as taken, and they can’t be chosen', async () => {
    addReservation({ startTime: '2026-11-16T17:30:00Z', endTime: '2026-11-16T18:30:00Z' });
    renderApp('/rooms/1');
    await seatsShown('5 of 6 free for this time');
    expect(seat('A1')).toHaveAccessibleName('A1, taken, power outlet, by a window');
    expect(seat('A1')).toBeDisabled();
    expect(seat('A2')).toBeEnabled();
  });

  it('offers only times the rules allow: on the grid, not past, within the hours and the horizon', async () => {
    const { user } = renderApp('/rooms/1');
    await seatsShown('6 of 6 free for this time');

    const dates = within(screen.getByRole('combobox', { name: 'Date' }))
      .getAllByRole('option')
      .map((option) => option.textContent);
    expect(dates).toEqual([
      'Today',
      'Tomorrow',
      'Wed, Nov 18',
      'Thu, Nov 19',
      'Fri, Nov 20',
      'Sat, Nov 21',
      'Sun, Nov 22',
      'Mon, Nov 23',
    ]);

    const startsToday = within(screen.getByRole('combobox', { name: 'Start' })).getAllByRole('option');
    expect(startsToday[0]).toHaveTextContent('9:00 AM');
    expect(startsToday.at(-1)).toHaveTextContent('9:30 PM');

    // A late start offers only the lengths that end by closing time.
    await user.selectOptions(screen.getByRole('combobox', { name: 'Start' }), '20:00');
    const lengths = within(screen.getByRole('combobox', { name: 'Length' }))
      .getAllByRole('option')
      .map((option) => option.textContent);
    expect(lengths).toEqual([
      '30 minutes · until 8:30 PM',
      '1 hour · until 9:00 PM',
      '1 hour 30 minutes · until 9:30 PM',
      '2 hours · until 10:00 PM',
    ]);

    // Seven days ahead, starts run up to the same time of day as now.
    await user.selectOptions(screen.getByRole('combobox', { name: 'Date' }), '2026-11-23');
    const lastDay = within(screen.getByRole('combobox', { name: 'Start' }))
      .getAllByRole('option')
      .map((option) => option.textContent);
    expect(lastDay).toEqual(['8:00 AM', '8:30 AM', '9:00 AM']);
    // Another date starts its times afresh.
    expect(currentLocation()).toBe('/rooms/1?date=2026-11-23');
    await waitFor(() => {
      expect(lastAvailabilityInterval()).toEqual({
        start: '2026-11-23T08:00:00-08:00',
        end: '2026-11-23T09:00:00-08:00',
      });
    });
  });

  it('keeps today’s date out of reach once its last start has passed', async () => {
    freezeTime('2026-11-17T05:31:00Z'); // 21:31 on Monday in Los Angeles
    renderApp('/rooms/1');
    await seatsShown('6 of 6 free for this time');
    const today = within(screen.getByRole('combobox', { name: 'Date' })).getByRole('option', {
      name: 'Today (no times left)',
    });
    expect(today).toBeDisabled();
    expect(screen.getByRole('combobox', { name: 'Date' })).toHaveDisplayValue('Tomorrow');
    expect(lastAvailabilityInterval().start).toBe('2026-11-17T08:00:00-08:00');
  });

  it('sends -07:00 after the spring-forward change, though today is still -08:00', async () => {
    freezeTime('2027-03-13T17:00:00Z'); // Saturday 13 March 2027, 09:00 PST; clocks go forward on Sunday
    const { user } = renderApp('/rooms/1?date=2027-03-14&start=10:00&duration=120');
    await seatsShown('6 of 6 free for this time');
    expect(lastAvailabilityInterval()).toEqual({
      start: '2027-03-14T10:00:00-07:00',
      end: '2027-03-14T12:00:00-07:00',
    });
    expect(screen.getByText(/All times are library time \(PDT\)/)).toBeVisible();
    await user.selectOptions(screen.getByRole('combobox', { name: 'Date' }), '2027-03-13');
    await waitFor(() => {
      expect(lastAvailabilityInterval().start).toBe('2027-03-13T09:00:00-08:00');
    });
  });

  it('sends -08:00 after the fall-back change', async () => {
    freezeTime('2026-10-31T16:00:00Z'); // Saturday 31 October 2026, 09:00 PDT
    renderApp('/rooms/1?date=2026-11-01&start=10:00&duration=60');
    await seatsShown('6 of 6 free for this time');
    expect(lastAvailabilityInterval()).toEqual({
      start: '2026-11-01T10:00:00-08:00',
      end: '2026-11-01T11:00:00-08:00',
    });
  });

  it('says so when the room doesn’t exist', async () => {
    renderApp('/rooms/999');
    expect(await screen.findByRole('heading', { level: 1, name: 'Room not found' })).toBeVisible();
  });

  it('doesn’t ask the server about an address that can’t be a room', async () => {
    renderApp('/rooms/abc');
    expect(await screen.findByRole('heading', { level: 1, name: 'Room not found' })).toBeVisible();
    expect(requests.filter((request) => request.url.pathname.startsWith('/api/v1/rooms'))).toHaveLength(0);
  });

  it('explains an availability failure without hiding the room', async () => {
    server.use(
      http.get(`${BASE}/rooms/:id/availability`, () =>
        HttpResponse.json(
          { status: 503, code: 'TEMPORARILY_UNAVAILABLE', detail: 'Try again shortly.' },
          { status: 503, headers: { 'Content-Type': 'application/problem+json', 'Retry-After': '1' } },
        ),
      ),
    );
    renderApp('/rooms/1');
    const alert = await screen.findByRole('alert');
    expect(alert).toHaveTextContent('Busy right now');
    expect(within(alert).getByRole('button', { name: 'Try again' })).toBeVisible();
    expect(screen.getByRole('heading', { level: 1, name: 'Quiet Study 1' })).toBeVisible();
    expect(seat('A1')).toHaveAccessibleName('A1, availability unknown, power outlet, by a window');
    expect(seat('A1')).toBeDisabled();
  });
});

describe('booking a seat', () => {
  const PATH = '/rooms/1?date=2026-11-17&start=14:00&duration=120';

  async function chooseSeatA1(user: ReturnType<typeof renderApp>['user']) {
    await seatsShown('6 of 6 free for this time');
    await user.click(seat('A1'));
    expect(seat('A1')).toHaveAttribute('aria-pressed', 'true');
  }

  it('summarises the choice, asks for confirmation, and books exactly that', async () => {
    const { user } = renderApp(PATH);
    expect(screen.queryByRole('button', { name: /^Book seat/ })).not.toBeInTheDocument();
    await chooseSeatA1(user);
    const panel = screen.getByRole('region', { name: 'Your booking' });
    expect(panel).toHaveTextContent('RoomQuiet Study 1 (Q01)');
    expect(panel).toHaveTextContent('SeatA1');
    expect(panel).toHaveTextContent('WhenTue, Nov 17 · 2:00 PM – 4:00 PM PST');
    expect(panel).toHaveTextContent('Length2 hours');

    await user.click(within(panel).getByRole('button', { name: 'Book seat A1' }));
    const dialog = screen.getByRole('dialog', { name: 'Confirm your booking' });
    expect(within(dialog).getByRole('button', { name: 'Confirm booking' })).toHaveFocus();
    expect(bookingRequests()).toHaveLength(0);

    await user.click(within(dialog).getByRole('button', { name: 'Confirm booking' }));
    const booked = await screen.findByRole('status', { name: '' });
    expect(booked).toHaveTextContent('Seat booked');
    expect(screen.getByRole('link', { name: 'View reservation' })).toHaveAttribute(
      'href',
      '/reservations/100',
    );
    expect(bookingRequests().map((request) => request.body)).toEqual([
      { seatId: seatA1?.id, startTime: '2026-11-17T14:00:00-08:00', endTime: '2026-11-17T16:00:00-08:00' },
    ]);
    // The availability is asked again, and the seat now shows as taken.
    await waitFor(() => {
      expect(seat('A1')).toHaveAccessibleName('A1, taken, power outlet, by a window');
    });
    expect(screen.queryByRole('dialog')).not.toBeInTheDocument();
  });

  it('books once, however fast the confirm button is clicked', async () => {
    const { user } = renderApp(PATH);
    await chooseSeatA1(user);
    await user.click(screen.getByRole('button', { name: 'Book seat A1' }));
    const confirm = within(screen.getByRole('dialog')).getByRole('button', { name: 'Confirm booking' });
    // Two clicks before React has re-rendered the button as busy.
    fireEvent.click(confirm);
    fireEvent.click(confirm);
    expect(await screen.findByText('Seat booked')).toBeVisible();
    expect(bookingRequests()).toHaveLength(1);
  });

  it('goes back without booking', async () => {
    const { user } = renderApp(PATH);
    await chooseSeatA1(user);
    const review = screen.getByRole('button', { name: 'Book seat A1' });
    await user.click(review);
    await user.click(screen.getByRole('button', { name: 'Go back' }));
    expect(screen.queryByRole('dialog')).not.toBeInTheDocument();
    expect(review).toHaveFocus();
    await user.click(review);
    await user.keyboard('{Escape}');
    expect(screen.queryByRole('dialog')).not.toBeInTheDocument();
    expect(bookingRequests()).toHaveLength(0);
  });

  it('explains a seat taken in the meantime, drops the choice and shows the seat as taken', async () => {
    const { user } = renderApp(PATH);
    await chooseSeatA1(user);
    // Someone else books the seat after this page asked which seats were free.
    addReservation({ startTime: '2026-11-17T22:30:00Z', endTime: '2026-11-17T23:30:00Z' });
    await user.click(screen.getByRole('button', { name: 'Book seat A1' }));
    await user.click(screen.getByRole('button', { name: 'Confirm booking' }));
    const alert = await screen.findByRole('alert');
    expect(alert).toHaveTextContent('Seat just taken');
    expect(screen.queryByRole('button', { name: /^Book seat/ })).not.toBeInTheDocument();
    await waitFor(() => {
      expect(seat('A1')).toHaveAccessibleName('A1, taken, power outlet, by a window');
    });
    await seatsShown('5 of 6 free for this time');
  });

  it('explains the reservation limit', async () => {
    server.use(
      http.post(`${BASE}/reservations`, () =>
        problem(409, 'RESERVATION_LIMIT_REACHED', 'You already have 3 active reservations.'),
      ),
    );
    const { user } = renderApp(PATH);
    await chooseSeatA1(user);
    await user.click(screen.getByRole('button', { name: 'Book seat A1' }));
    await user.click(screen.getByRole('button', { name: 'Confirm booking' }));
    const alert = await screen.findByRole('alert');
    expect(alert).toHaveTextContent('Reservation limit reached');
    expect(alert).toHaveTextContent('You can hold at most 3 reservations that haven’t ended.');
    expect(screen.queryByRole('dialog')).not.toBeInTheDocument();
    // The choice stays, to try again later.
    expect(screen.getByRole('button', { name: 'Book seat A1' })).toBeEnabled();
  });

  it('explains an overlapping booking of the student’s own', async () => {
    server.use(
      http.post(`${BASE}/reservations`, () =>
        problem(409, 'OVERLAPPING_RESERVATION', 'You already have a reservation during this time.'),
      ),
    );
    const { user } = renderApp(PATH);
    await chooseSeatA1(user);
    await user.click(screen.getByRole('button', { name: 'Book seat A1' }));
    await user.click(screen.getByRole('button', { name: 'Confirm booking' }));
    expect(await screen.findByRole('alert')).toHaveTextContent('You’re already booked then');
  });

  it('explains a busy server (503), with its Retry-After, and that nothing was booked', async () => {
    server.use(
      http.post(`${BASE}/reservations`, () =>
        HttpResponse.json(
          { status: 503, code: 'TEMPORARILY_UNAVAILABLE', detail: 'Try again shortly.' },
          { status: 503, headers: { 'Content-Type': 'application/problem+json', 'Retry-After': '2' } },
        ),
      ),
    );
    const { user } = renderApp(PATH);
    await chooseSeatA1(user);
    await user.click(screen.getByRole('button', { name: 'Book seat A1' }));
    await user.click(screen.getByRole('button', { name: 'Confirm booking' }));
    const alert = await screen.findByRole('alert');
    expect(alert).toHaveTextContent('Busy right now');
    expect(alert).toHaveTextContent('nothing was changed');
    expect(alert).toHaveTextContent('(about 2 s)');
  });

  it('shows the server’s refusal of a time, such as one that has just started', async () => {
    server.use(
      http.post(`${BASE}/reservations`, () =>
        problem(400, 'START_TIME_IN_PAST', 'The reservation must not start in the past.'),
      ),
    );
    const { user } = renderApp(PATH);
    await chooseSeatA1(user);
    await user.click(screen.getByRole('button', { name: 'Book seat A1' }));
    await user.click(screen.getByRole('button', { name: 'Confirm booking' }));
    expect(await screen.findByRole('alert')).toHaveTextContent('Time has passed');
  });

  it('shows the server’s own words for a time beyond the horizon', async () => {
    server.use(
      http.post(`${BASE}/reservations`, () =>
        problem(
          400,
          'BEYOND_BOOKING_HORIZON',
          'Reservations can start at most 7 days ahead, by 2026-11-23T09:00-08:00.',
        ),
      ),
    );
    const { user } = renderApp(PATH);
    await chooseSeatA1(user);
    await user.click(screen.getByRole('button', { name: 'Book seat A1' }));
    await user.click(screen.getByRole('button', { name: 'Confirm booking' }));
    const alert = await screen.findByRole('alert');
    expect(alert).toHaveTextContent('Too far ahead');
    expect(alert).toHaveTextContent('by 2026-11-23T09:00-08:00');
  });

  it('forgets the choice of seat when another time is chosen and the seat isn’t free then', async () => {
    addReservation({ startTime: '2026-11-17T17:00:00Z', endTime: '2026-11-17T18:00:00Z' }); // A1, 09:00–10:00
    const { user } = renderApp(PATH);
    await chooseSeatA1(user);
    await user.selectOptions(screen.getByRole('combobox', { name: 'Start' }), '09:00');
    await waitFor(() => {
      expect(seat('A1')).toBeDisabled();
    });
    expect(screen.queryByRole('button', { name: /^Book seat/ })).not.toBeInTheDocument();
  });

  it('closes the confirmation and books nothing when the start under review begins, and never reopens it', async () => {
    // 1:59:40 PM in Los Angeles; the page's clock (useNow, every 30 s) is a timer here, so the test moves it.
    vi.useFakeTimers({
      toFake: ['Date', 'setInterval', 'clearInterval'],
      now: new Date('2026-11-16T21:59:40Z'),
    });
    const { user } = renderApp('/rooms/1?date=2026-11-16&start=14:00&duration=60');
    await chooseSeatA1(user);
    await user.click(screen.getByRole('button', { name: 'Book seat A1' }));
    expect(screen.getByRole('dialog', { name: 'Confirm your booking' })).toHaveTextContent(
      'Mon, Nov 16 · 2:00 PM – 3:00 PM PST',
    );

    // 2:00:10 PM: that start has begun, so the page now offers 2:30 PM instead.
    act(() => {
      vi.advanceTimersByTime(30_000);
    });

    expect(await screen.findByRole('alert')).toHaveTextContent('Your choice changed');
    expect(screen.queryByRole('dialog')).not.toBeInTheDocument();
    // Once the seats for 2:30 PM have loaded, A1 is free and chosen again, but nothing reopens by itself.
    await waitFor(() => {
      expect(lastAvailabilityInterval()).toEqual({
        start: '2026-11-16T14:30:00-08:00',
        end: '2026-11-16T15:30:00-08:00',
      });
    });
    const panel = screen.getByRole('region', { name: 'Your booking' });
    await waitFor(() => {
      expect(panel).toHaveTextContent('WhenMon, Nov 16 · 2:30 PM – 3:30 PM PST');
    });
    expect(screen.queryByRole('dialog')).not.toBeInTheDocument();
    expect(bookingRequests()).toHaveLength(0);

    // Reviewing again shows the new time, and confirming books exactly that.
    await user.click(within(panel).getByRole('button', { name: 'Book seat A1' }));
    const dialog = screen.getByRole('dialog', { name: 'Confirm your booking' });
    expect(dialog).toHaveTextContent('Mon, Nov 16 · 2:30 PM – 3:30 PM PST');
    await user.click(within(dialog).getByRole('button', { name: 'Confirm booking' }));
    expect(await screen.findByText('Seat booked')).toBeVisible();
    expect(bookingRequests().map((request) => request.body)).toEqual([
      { seatId: seatA1?.id, startTime: '2026-11-16T14:30:00-08:00', endTime: '2026-11-16T15:30:00-08:00' },
    ]);
  });
});

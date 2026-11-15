import { screen, waitFor, within } from '@testing-library/react';
import { http, HttpResponse } from 'msw';
import { describe, expect, it } from 'vitest';
import type { RoomSummary } from '../api/types';
import { BASE, problem, requests } from '../test/fakeApi';
import { currentLocation, renderApp } from '../test/render';
import { server } from '../test/server';

function roomRequests() {
  return requests.filter((request) => request.method === 'GET' && request.url.pathname === '/api/v1/rooms');
}

function lastRoomQuery(): Record<string, string[]> {
  const url = roomRequests().at(-1)?.url;
  const query: Record<string, string[]> = {};
  url?.searchParams.forEach((value, key) => {
    (query[key] ??= []).push(value);
  });
  return query;
}

function roomNames(): string[] {
  return screen.getAllByRole('heading', { level: 3 }).map((heading) => heading.textContent);
}

describe('browsing rooms', () => {
  it('loads the real list once, then shows each room with its facts and a link to it', async () => {
    renderApp('/rooms');
    expect(screen.getByText('Loading rooms…')).toBeVisible();
    expect(await screen.findByRole('heading', { level: 2, name: '3 rooms' })).toBeVisible();
    expect(roomNames()).toEqual(['Computer Lab', 'Group Room Atrium', 'Quiet Study 1']);

    const group = screen.getByRole('link', { name: 'Group Room Atrium' });
    expect(group).toHaveAttribute('href', '/rooms/2');
    const card = group.closest('article');
    if (card === null) {
      throw new Error('The link isn’t in a room card');
    }
    const facts = within(card);
    expect(facts.getByText('Group study')).toBeVisible();
    expect(facts.getByText('Floor 2')).toBeVisible();
    expect(facts.getByText('4 seats')).toBeVisible();
    expect(facts.getByText('8:00 AM – 10:00 PM')).toBeVisible();
    expect(facts.getByRole('list', { name: 'Amenities' })).toHaveTextContent('ProjectorWhiteboard');

    // One request, with the backend's defaults spelled out.
    expect(roomRequests()).toHaveLength(1);
    expect(lastRoomQuery()).toEqual({ page: ['0'], size: ['10'], sort: ['code,asc'] });
  });

  it('filters by type at once, and keeps the filter in the URL', async () => {
    const { user } = renderApp('/rooms');
    await screen.findByRole('heading', { level: 2, name: '3 rooms' });
    await user.selectOptions(screen.getByRole('combobox', { name: 'Room type' }), 'GROUP');
    expect(await screen.findByRole('heading', { level: 2, name: '1 room' })).toBeVisible();
    expect(roomNames()).toEqual(['Group Room Atrium']);
    expect(currentLocation()).toBe('/rooms?type=GROUP');
    expect(lastRoomQuery()).toMatchObject({ type: ['GROUP'], page: ['0'] });
  });

  it('asks for every ticked amenity', async () => {
    const { user } = renderApp('/rooms');
    await screen.findByRole('heading', { level: 2, name: '3 rooms' });
    await user.click(screen.getByRole('checkbox', { name: 'Whiteboard' }));
    expect(await screen.findByRole('heading', { level: 2, name: '2 rooms' })).toBeVisible();
    await user.click(screen.getByRole('checkbox', { name: 'Projector' }));
    expect(await screen.findByRole('heading', { level: 2, name: '1 room' })).toBeVisible();
    expect(currentLocation()).toBe('/rooms?amenity=WHITEBOARD&amenity=PROJECTOR');
    expect(lastRoomQuery()).toMatchObject({ amenity: ['WHITEBOARD', 'PROJECTOR'] });
  });

  it('applies a typed number when the field is left or on Enter, so “12” never searches floor 1 first', async () => {
    const { user } = renderApp('/rooms');
    await screen.findByRole('heading', { level: 2, name: '3 rooms' });
    const floor = screen.getByRole('spinbutton', { name: 'Floor' });
    await user.type(floor, '12');
    expect(roomRequests()).toHaveLength(1);
    await user.tab();
    expect(await screen.findByText('No rooms match these filters')).toBeVisible();
    expect(currentLocation()).toBe('/rooms?floor=12');
    expect(roomRequests().map((request) => request.url.searchParams.get('floor'))).toEqual([null, '12']);

    // Enter applies too, and the field keeps its focus: it isn't rebuilt under the cursor.
    const seats = screen.getByRole('spinbutton', { name: 'At least this many seats' });
    await user.clear(floor);
    await user.type(seats, '4{Enter}');
    await waitFor(() => {
      expect(currentLocation()).toBe('/rooms?minSeats=4');
    });
    expect(seats).toHaveFocus();
    expect(screen.getByRole('spinbutton', { name: 'At least this many seats' })).toBe(seats);
    expect(await screen.findByRole('heading', { level: 2, name: '2 rooms' })).toBeVisible();
  });

  it('reads the search from the URL, ignoring values the backend would refuse', async () => {
    renderApp('/rooms?type=GROUP&amenity=PROJECTOR&amenity=JACUZZI&minSeats=4&size=7&sort=price,asc');
    expect(await screen.findByRole('heading', { level: 2, name: '1 room' })).toBeVisible();
    expect(screen.getByRole('combobox', { name: 'Room type' })).toHaveValue('GROUP');
    expect(screen.getByRole('checkbox', { name: 'Projector' })).toBeChecked();
    expect(screen.getByRole('spinbutton', { name: 'At least this many seats' })).toHaveValue(4);
    expect(lastRoomQuery()).toEqual({
      type: ['GROUP'],
      amenity: ['PROJECTOR'],
      minSeats: ['4'],
      page: ['0'],
      size: ['10'],
      sort: ['code,asc'],
    });
  });

  it('says when nothing matches, and clears every filter in one go', async () => {
    const { user } = renderApp('/rooms?floor=9&type=QUIET');
    expect(await screen.findByText('No rooms match these filters')).toBeVisible();
    expect(screen.getByRole('spinbutton', { name: 'Floor' })).toHaveValue(9);
    await user.click(screen.getByRole('button', { name: 'Clear filters' }));
    expect(await screen.findByRole('heading', { level: 2, name: '3 rooms' })).toBeVisible();
    expect(currentLocation()).toBe('/rooms');
    expect(screen.getByRole('spinbutton', { name: 'Floor' })).toHaveValue(null);
    expect(screen.getByRole('combobox', { name: 'Room type' })).toHaveValue('');
  });

  it('sorts on the server', async () => {
    const { user } = renderApp('/rooms');
    await screen.findByRole('heading', { level: 2, name: '3 rooms' });
    await user.selectOptions(screen.getByRole('combobox', { name: 'Sort by' }), 'name,desc');
    await waitFor(() => {
      expect(roomNames()).toEqual(['Quiet Study 1', 'Group Room Atrium', 'Computer Lab']);
    });
    expect(currentLocation()).toBe('/rooms?sort=name%2Cdesc');
    expect(lastRoomQuery()).toMatchObject({ sort: ['name,desc'] });
  });
});

describe('room pages', () => {
  const many: RoomSummary[] = Array.from({ length: 23 }, (_, index) => ({
    id: 1000 + index,
    code: `R${String(index + 1).padStart(2, '0')}`,
    name: `Reading Room ${String(index + 1)}`,
    floor: 1,
    roomType: 'QUIET',
    openingHours: { opensAt: '08:00:00', closesAt: '22:00:00' },
    amenities: [],
    activeSeats: 4,
  }));
  const asked: string[] = [];

  function serveManyRooms() {
    asked.length = 0;
    server.use(
      http.get(`${BASE}/rooms`, ({ request }) => {
        const url = new URL(request.url);
        asked.push(url.search);
        const page = Number(url.searchParams.get('page'));
        const size = Number(url.searchParams.get('size'));
        return HttpResponse.json({
          content: many.slice(page * size, page * size + size),
          page,
          size,
          totalElements: many.length,
          totalPages: Math.ceil(many.length / size),
        });
      }),
    );
  }

  it('page through the server’s pages, with the page in the URL', async () => {
    serveManyRooms();
    const { user } = renderApp('/rooms');
    expect(await screen.findByRole('heading', { level: 2, name: '23 rooms · showing 1–10' })).toBeVisible();
    const pages = screen.getByRole('navigation', { name: 'Room pages' });
    expect(within(pages).getByRole('button', { name: 'Page 1' })).toHaveAttribute('aria-current', 'page');
    expect(within(pages).getByRole('button', { name: 'Previous' })).toBeDisabled();

    await user.click(within(pages).getByRole('button', { name: 'Page 2' }));
    expect(await screen.findByRole('heading', { level: 2, name: '23 rooms · showing 11–20' })).toBeVisible();
    expect(currentLocation()).toBe('/rooms?page=1');
    expect(roomNames()[0]).toBe('Reading Room 11');

    await user.click(within(pages).getByRole('button', { name: 'Next' }));
    expect(await screen.findByRole('heading', { level: 2, name: '23 rooms · showing 21–23' })).toBeVisible();
    expect(within(pages).getByRole('button', { name: 'Next' })).toBeDisabled();
    expect(within(pages).getByText('Page 3 of 3')).toBeInTheDocument();

    // A new page size starts again from the first page.
    await user.selectOptions(screen.getByRole('combobox', { name: 'Per page' }), '20');
    expect(await screen.findByRole('heading', { level: 2, name: '23 rooms · showing 1–20' })).toBeVisible();
    expect(currentLocation()).toBe('/rooms?size=20');
    expect(asked).toEqual([
      '?page=0&size=10&sort=code%2Casc',
      '?page=1&size=10&sort=code%2Casc',
      '?page=2&size=10&sort=code%2Casc',
      '?page=0&size=20&sort=code%2Casc',
    ]);
  });
});

describe('when the room list can’t be loaded', () => {
  it('explains a server error and loads again on request', async () => {
    server.use(
      http.get(
        `${BASE}/rooms`,
        () => problem(500, 'INTERNAL_SERVER_ERROR', 'java.lang.NullPointerException'),
        { once: true },
      ),
    );
    const { user } = renderApp('/rooms');
    const alert = await screen.findByRole('alert');
    expect(alert).toHaveTextContent('Server error');
    expect(alert).not.toHaveTextContent('NullPointerException');
    await user.click(within(alert).getByRole('button', { name: 'Try again' }));
    expect(await screen.findByRole('heading', { level: 2, name: '3 rooms' })).toBeVisible();
    expect(screen.queryByRole('alert')).not.toBeInTheDocument();
  });

  it('says when the server can’t be reached', async () => {
    server.use(http.get(`${BASE}/rooms`, () => HttpResponse.error()));
    renderApp('/rooms');
    expect(await screen.findByRole('alert')).toHaveTextContent('Can’t reach the server');
  });

  it('says when the account isn’t allowed (403)', async () => {
    server.use(http.get(`${BASE}/rooms`, () => problem(403, 'ACCESS_DENIED', 'Access is denied.')));
    renderApp('/rooms');
    const alert = await screen.findByRole('alert');
    expect(alert).toHaveTextContent('Not allowed');
    expect(alert).toHaveTextContent('Your account doesn’t have permission to do this.');
  });
});

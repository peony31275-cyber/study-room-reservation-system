import { screen, waitFor, within } from '@testing-library/react';
import { http, HttpResponse } from 'msw';
import { beforeAll, describe, expect, it } from 'vitest';
import type { AdminRoomSummary } from '../../api/admin';
import { BASE, changeRoomElsewhere, changeSeatElsewhere, problem, requests } from '../../test/fakeApi';
import { currentLocation, preloadAdminArea, renderApp } from '../../test/render';
import { server } from '../../test/server';

beforeAll(async () => {
  await preloadAdminArea();
});

function roomRequests() {
  return requests.filter((request) => request.url.pathname === '/api/v1/admin/rooms');
}

function rows() {
  return within(screen.getByRole('table')).getAllByRole('row').slice(1);
}

function rowAt(index: number) {
  const found = rows()[index];
  if (found === undefined) {
    throw new Error(`No row ${String(index)}`);
  }
  return found;
}

describe('the admin room list', () => {
  it('lists every room, inactive ones included, from the admin endpoint', async () => {
    changeRoomElsewhere(2, { active: false });
    changeSeatElsewhere(101, { active: false });
    renderApp('/admin/rooms', { as: 'admin' });
    expect(await screen.findByRole('heading', { level: 2, name: '3 rooms' })).toBeVisible();
    expect(rows().map((row) => within(row).getByRole('rowheader').textContent)).toEqual([
      'Computer Lab C01 Floor 3 · Computer room',
      'Group Room Atrium G01 Floor 2 · Group study',
      'Quiet Study 1 Q01 Floor 1 · Quiet study',
    ]);
    const group = rowAt(1);
    expect(within(group).getByText('Inactive')).toBeVisible();
    expect(within(group).getByText('Projector, Whiteboard')).toBeVisible();
    const quiet = rowAt(2);
    expect(quiet).toHaveTextContent('5 of 6');
    expect(within(quiet).getByRole('link', { name: 'Quiet Study 1' })).toHaveAttribute(
      'href',
      '/admin/rooms/1',
    );
    expect(within(quiet).getByRole('link', { name: 'Edit Q01' })).toHaveAttribute(
      'href',
      '/admin/rooms/1/edit',
    );

    // Never the student endpoint, which hides inactive rooms.
    expect(requests.some((request) => request.url.pathname === '/api/v1/rooms')).toBe(false);
    expect(roomRequests()).toHaveLength(1);
  });

  it('filters by status, type, floor and amenity on the server, and keeps them in the URL', async () => {
    changeRoomElsewhere(2, { active: false });
    const { user } = renderApp('/admin/rooms', { as: 'admin' });
    await screen.findByRole('heading', { level: 2, name: '3 rooms' });

    await user.selectOptions(screen.getByRole('combobox', { name: 'Status' }), 'inactive');
    expect(await screen.findByRole('heading', { level: 2, name: '1 room' })).toBeVisible();
    expect(currentLocation()).toBe('/admin/rooms?status=inactive');
    expect(roomRequests().at(-1)?.url.searchParams.get('active')).toBe('false');

    await user.selectOptions(screen.getByRole('combobox', { name: 'Status' }), 'all');
    await user.click(screen.getByRole('checkbox', { name: 'Whiteboard' }));
    expect(await screen.findByRole('heading', { level: 2, name: '2 rooms' })).toBeVisible();
    await user.type(screen.getByRole('spinbutton', { name: 'Floor' }), '2{Enter}');
    expect(await screen.findByRole('heading', { level: 2, name: '1 room' })).toBeVisible();
    expect(currentLocation()).toBe('/admin/rooms?floor=2&amenity=WHITEBOARD');
    const query = roomRequests().at(-1)?.url.searchParams;
    expect(query?.get('active')).toBeNull();
    expect(query?.get('floor')).toBe('2');
    expect(query?.getAll('amenity')).toEqual(['WHITEBOARD']);

    await user.click(screen.getByRole('button', { name: 'Clear filters' }));
    expect(await screen.findByRole('heading', { level: 2, name: '3 rooms' })).toBeVisible();
    expect(currentLocation()).toBe('/admin/rooms');
  });

  it('says when nothing matches', async () => {
    const { user } = renderApp('/admin/rooms?status=inactive', { as: 'admin' });
    expect(await screen.findByText('No rooms match these filters')).toBeVisible();
    const empty = screen.getByText('No rooms match these filters').parentElement;
    if (empty === null) {
      throw new Error('No empty state');
    }
    await user.click(within(empty).getByRole('button', { name: 'Clear filters' }));
    expect(await screen.findByRole('heading', { level: 2, name: '3 rooms' })).toBeVisible();
  });

  it('pages through the server’s pages', async () => {
    const many: AdminRoomSummary[] = Array.from({ length: 23 }, (_, index) => ({
      id: 100 + index,
      code: `R${String(index + 1).padStart(2, '0')}`,
      name: `Reading Room ${String(index + 1)}`,
      floor: 1,
      roomType: 'QUIET',
      openingHours: { opensAt: '08:00:00', closesAt: '22:00:00' },
      amenities: [],
      active: index % 2 === 0,
      totalSeats: 4,
      activeSeats: 4,
      version: 0,
      updatedAt: '2026-11-01T16:00:00Z',
    }));
    const asked: string[] = [];
    server.use(
      http.get(`${BASE}/admin/rooms`, ({ request }) => {
        const url = new URL(request.url);
        asked.push(url.search);
        const pageNumber = Number(url.searchParams.get('page'));
        const size = Number(url.searchParams.get('size'));
        return HttpResponse.json({
          content: many.slice(pageNumber * size, pageNumber * size + size),
          page: pageNumber,
          size,
          totalElements: many.length,
          totalPages: Math.ceil(many.length / size),
        });
      }),
    );
    const { user } = renderApp('/admin/rooms', { as: 'admin' });
    expect(await screen.findByRole('heading', { level: 2, name: '23 rooms · showing 1–10' })).toBeVisible();
    await user.click(screen.getByRole('button', { name: 'Page 3' }));
    expect(await screen.findByRole('heading', { level: 2, name: '23 rooms · showing 21–23' })).toBeVisible();
    expect(currentLocation()).toBe('/admin/rooms?page=2');
    await user.selectOptions(screen.getByRole('combobox', { name: 'Sort by' }), 'name,desc');
    await waitFor(() => {
      expect(asked.at(-1)).toBe('?page=0&size=10&sort=name%2Cdesc');
    });
  });

  it('explains a failure to load, and tries again', async () => {
    server.use(http.get(`${BASE}/admin/rooms`, () => problem(503, 'SERVER_BUSY', 'Busy.'), { once: true }));
    const { user } = renderApp('/admin/rooms', { as: 'admin' });
    const alert = await screen.findByRole('alert');
    expect(alert).toHaveTextContent('Busy right now');
    await user.click(within(alert).getByRole('button', { name: 'Try again' }));
    expect(await screen.findByRole('heading', { level: 2, name: '3 rooms' })).toBeVisible();
  });
});

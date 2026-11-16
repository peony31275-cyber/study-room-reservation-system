import { screen, waitFor, within } from '@testing-library/react';
import { http } from 'msw';
import { beforeAll, beforeEach, describe, expect, it } from 'vitest';
import {
  addReservation,
  BASE,
  changeRoomElsewhere,
  changeSeatElsewhere,
  problem,
  requests,
  reservationsInFake,
  roomsInFake,
} from '../../test/fakeApi';
import { freezeTime, preloadAdminArea, renderApp } from '../../test/render';
import { server } from '../../test/server';

beforeAll(async () => {
  await preloadAdminArea();
});

type User = ReturnType<typeof renderApp>['user'];

function patches(path: string) {
  return requests.filter((request) => request.method === 'PATCH' && request.url.pathname === path);
}

function seatRow(label: string) {
  const table = within(screen.getByRole('region', { name: 'Seats' })).getByRole('table');
  const row = within(table)
    .getAllByRole('row')
    .find((item) => within(item).queryByRole('rowheader')?.textContent === label);
  if (row === undefined) {
    throw new Error(`No row for seat ${label}`);
  }
  return row;
}

function seatLabels() {
  const table = within(screen.getByRole('region', { name: 'Seats' })).getByRole('table');
  return within(table)
    .getAllByRole('rowheader')
    .map((cell) => cell.textContent);
}

async function openRoom(path = '/admin/rooms/1') {
  const rendered = renderApp(path, { as: 'admin' });
  await screen.findByRole('heading', { level: 1, name: 'Quiet Study 1' });
  return rendered;
}

beforeEach(() => {
  // Monday 16 November 2026, 09:00 in Los Angeles.
  freezeTime();
});

describe('a room’s page', () => {
  it('shows the room as administrators see it, with every seat', async () => {
    changeSeatElsewhere(104, { active: false });
    await openRoom();
    const details = screen.getByRole('region', { name: 'Details' });
    expect(details).toHaveTextContent('CodeQ01');
    expect(details).toHaveTextContent('Opening hours8:00 AM – 10:00 PM, library time');
    expect(details).toHaveTextContent('AmenitiesWhiteboard');
    expect(details).toHaveTextContent('DescriptionSilent study.');
    expect(screen.getByRole('region', { name: 'Seats' })).toHaveTextContent('5 in service · 1 retired');
    expect(seatLabels()).toEqual(['A1', 'A2', 'A3', 'A10', 'B1', 'B2']);
    expect(within(seatRow('A10')).getByText('Retired')).toBeVisible();
    expect(within(seatRow('A1')).getAllByText('Yes')).toHaveLength(2);
    expect(screen.getByRole('link', { name: 'Edit details' })).toHaveAttribute('href', '/admin/rooms/1/edit');
  });
});

describe('the room’s status', () => {
  it('deactivates only after a confirmation, with the version on screen', async () => {
    const { user } = await openRoom();
    const status = screen.getByRole('region', { name: 'Status' });
    await user.click(within(status).getByRole('button', { name: 'Deactivate room' }));
    const dialog = screen.getByRole('dialog', { name: 'Deactivate Q01?' });
    expect(within(dialog).getByRole('button', { name: 'Keep it active' })).toHaveFocus();
    expect(patches('/api/v1/admin/rooms/1/status')).toHaveLength(0);
    await user.click(within(dialog).getByRole('button', { name: 'Deactivate room' }));

    expect((await screen.findByText('Room deactivated')).parentElement).toHaveTextContent(
      'Q01 is hidden from students (version 1). Nothing was deleted.',
    );
    expect(patches('/api/v1/admin/rooms/1/status').map((request) => request.body)).toEqual([
      { active: false, version: 0 },
    ]);
    expect(within(status).getByText('Inactive')).toBeVisible();
    expect(screen.getByText('Version 1')).toBeVisible();

    await user.click(within(status).getByRole('button', { name: 'Activate room' }));
    expect(await screen.findByText('Room activated')).toBeVisible();
    expect(patches('/api/v1/admin/rooms/1/status').at(-1)?.body).toEqual({ active: true, version: 1 });
  });

  it('explains why a room with reservations in effect can’t be deactivated, and cancels nothing', async () => {
    const reservation = addReservation({
      startTime: '2026-11-17T18:00:00Z',
      endTime: '2026-11-17T19:00:00Z',
    });
    const { user } = await openRoom();
    const status = screen.getByRole('region', { name: 'Status' });
    await user.click(within(status).getByRole('button', { name: 'Deactivate room' }));
    await user.click(within(screen.getByRole('dialog')).getByRole('button', { name: 'Deactivate room' }));

    const alert = await within(status).findByRole('alert');
    expect(alert).toHaveTextContent('The room still has reservations');
    expect(alert).toHaveTextContent('Nothing was changed, and no reservation was cancelled');
    expect(within(alert).getByRole('link', { name: 'See the reservations that block it' })).toHaveAttribute(
      'href',
      '/admin/reservations?status=CONFIRMED&status=CHECKED_IN&roomId=1&when=upcoming',
    );
    expect(within(status).getByText('Active')).toBeVisible();
    expect(roomsInFake()[0]?.active).toBe(true);
    expect(reservationsInFake().find((item) => item.id === reservation.id)?.status).toBe('CONFIRMED');
  });

  it('explains a stale version, and shows the latest', async () => {
    const { user } = await openRoom();
    changeRoomElsewhere(1, { name: 'Quiet Study 1' });
    const status = screen.getByRole('region', { name: 'Status' });
    await user.click(within(status).getByRole('button', { name: 'Deactivate room' }));
    await user.click(within(screen.getByRole('dialog')).getByRole('button', { name: 'Deactivate room' }));
    expect(await within(status).findByRole('alert')).toHaveTextContent('The room changed in the meantime');
    expect(await screen.findByText('Version 1')).toBeVisible();
    expect(roomsInFake()[0]?.active).toBe(true);
  });
});

describe('adding seats', () => {
  async function openPanel(user: User) {
    await user.click(screen.getByRole('button', { name: 'Add seats' }));
    return screen.getByRole('form', { name: 'Add seats to Q01' });
  }

  it('adds a numbered row in one request, and the counts follow', async () => {
    const { user } = await openRoom();
    const panel = await openPanel(user);
    // Rows A and B are taken: the next free row is offered.
    expect(within(panel).getByRole('textbox', { name: 'Prefix' })).toHaveValue('C');
    const last = within(panel).getByRole('spinbutton', { name: 'Last number' });
    await user.clear(last);
    await user.type(last, '3');
    await user.click(within(panel).getByRole('checkbox', { name: 'A power outlet' }));
    expect(within(panel).getByRole('list', { name: 'New seats' })).toHaveTextContent('C1C2C3');
    await user.click(within(panel).getByRole('button', { name: 'Add 3 new seats' }));

    expect((await screen.findByText('3 seats added')).parentElement).toHaveTextContent(
      'C1, C2, C3 are in service in Q01.',
    );
    expect(requests.filter((request) => request.method === 'POST').map((request) => request.body)).toEqual([
      {
        seats: [
          { label: 'C1', hasPowerOutlet: true, nearWindow: false },
          { label: 'C2', hasPowerOutlet: true, nearWindow: false },
          { label: 'C3', hasPowerOutlet: true, nearWindow: false },
        ],
      },
    ]);
    await waitFor(() => {
      expect(screen.getByRole('region', { name: 'Seats' })).toHaveTextContent('9 in service · 0 retired');
    });
    expect(seatLabels()).toEqual(['A1', 'A2', 'A3', 'A10', 'B1', 'B2', 'C1', 'C2', 'C3']);
    expect(screen.queryByRole('form', { name: 'Add seats to Q01' })).not.toBeInTheDocument();
  });

  it('shows what the server would refuse before sending: repeats, labels in use (retired too), bad labels', async () => {
    changeSeatElsewhere(106, { active: false }); // B2, retired
    const { user } = await openRoom();
    const panel = await openPanel(user);
    await user.selectOptions(within(panel).getByRole('combobox', { name: 'Name them' }), 'list');
    await user.type(within(panel).getByRole('textbox', { name: 'Labels' }), 'c1, c1, b2, d--1, C2');
    expect(within(panel).getByText('Listed more than once: C1.')).toBeVisible();
    expect(within(panel).getByText('Already used in this room, retired seats included: B2.')).toBeVisible();
    expect(within(panel).getByText(/^Not valid labels: D--1\./)).toBeVisible();
    await user.click(within(panel).getByRole('button', { name: 'Add 5 new seats' }));
    expect(within(panel).getByRole('alert')).toHaveTextContent('These seats can’t be added yet');
    expect(requests.filter((request) => request.method === 'POST')).toHaveLength(0);
  });

  it('refuses more than 200 seats in one request', async () => {
    const { user } = await openRoom();
    const panel = await openPanel(user);
    const last = within(panel).getByRole('spinbutton', { name: 'Last number' });
    await user.clear(last);
    await user.type(last, '201');
    expect(within(panel).getByText('One request adds at most 200 seats.')).toBeVisible();
  });

  it('explains a label another administrator took in the meantime', async () => {
    server.use(
      http.post(`${BASE}/admin/rooms/:id/seats`, () =>
        problem(409, 'DUPLICATE_SEAT_LABEL', 'Room 1 already has seats labelled C1. No seat was created.'),
      ),
    );
    const { user } = await openRoom();
    const panel = await openPanel(user);
    await user.click(within(panel).getByRole('button', { name: 'Add 10 new seats' }));
    expect(await within(panel).findByRole('alert')).toHaveTextContent('Seat label in use');
  });
});

describe('editing a seat', () => {
  it('sends only what changed, with the seat’s version', async () => {
    const { user } = await openRoom();
    await user.click(within(seatRow('A1')).getByRole('button', { name: 'Edit seat A1' }));
    const dialog = screen.getByRole('dialog', { name: 'Edit seat A1' });
    const label = within(dialog).getByRole('textbox', { name: /Label/ });
    expect(label).toHaveFocus();
    await user.clear(label);
    await user.type(label, 'a11');
    await user.click(within(dialog).getByRole('checkbox', { name: 'Power outlet' }));
    await user.click(within(dialog).getByRole('button', { name: 'Save seat' }));

    expect((await screen.findByText('Seat A11 saved')).parentElement).toHaveTextContent(
      'It’s now at version 1.',
    );
    expect(patches('/api/v1/admin/seats/101').map((request) => request.body)).toEqual([
      { label: 'A11', hasPowerOutlet: false, version: 0 },
    ]);
    expect(screen.queryByRole('dialog')).not.toBeInTheDocument();
    await waitFor(() => {
      expect(seatLabels()).toEqual(['A2', 'A3', 'A10', 'A11', 'B1', 'B2']);
    });
  });

  it('refuses a label another seat of the room has, before sending', async () => {
    const { user } = await openRoom();
    await user.click(within(seatRow('A1')).getByRole('button', { name: 'Edit seat A1' }));
    const dialog = screen.getByRole('dialog', { name: 'Edit seat A1' });
    const label = within(dialog).getByRole('textbox', { name: /Label/ });
    await user.clear(label);
    await user.type(label, 'b2');
    await user.click(within(dialog).getByRole('button', { name: 'Save seat' }));
    expect(
      within(dialog).getByText('Another seat of this room already has this label (retired seats included).'),
    ).toBeVisible();
    expect(patches('/api/v1/admin/seats/101')).toHaveLength(0);
  });

  it('never overwrites a newer version of the seat', async () => {
    const { user } = await openRoom();
    await user.click(within(seatRow('A1')).getByRole('button', { name: 'Edit seat A1' }));
    changeSeatElsewhere(101, { nearWindow: false });
    const dialog = screen.getByRole('dialog', { name: 'Edit seat A1' });
    await user.click(within(dialog).getByRole('checkbox', { name: 'Power outlet' }));
    await user.click(within(dialog).getByRole('button', { name: 'Save seat' }));
    const alert = await within(dialog).findByRole('alert');
    expect(alert).toHaveTextContent('This seat changed in the meantime');
    await waitFor(() => {
      expect(alert).toHaveTextContent('It’s now at version 1.');
    });
    await user.click(within(alert).getByRole('button', { name: 'Load the latest version' }));
    expect(within(dialog).getByRole('checkbox', { name: 'By a window' })).not.toBeChecked();
    expect(within(dialog).getByRole('checkbox', { name: 'Power outlet' })).toBeChecked();
    await user.click(within(dialog).getByRole('checkbox', { name: 'Power outlet' }));
    await user.click(within(dialog).getByRole('button', { name: 'Save seat' }));
    await screen.findByText('Seat A1 saved');
    expect(patches('/api/v1/admin/seats/101').map((request) => request.body)).toEqual([
      { hasPowerOutlet: false, version: 0 },
      { hasPowerOutlet: false, version: 1 },
    ]);
  });
});

describe('retiring and reinstating a seat', () => {
  it('retires after a confirmation, and reinstates', async () => {
    const { user } = await openRoom();
    await user.click(within(seatRow('A2')).getByRole('button', { name: 'Retire seat A2' }));
    const dialog = screen.getByRole('dialog', { name: 'Retire seat A2?' });
    expect(within(dialog).getByRole('button', { name: 'Keep it in service' })).toHaveFocus();
    await user.click(within(dialog).getByRole('button', { name: 'Retire seat' }));
    expect(await screen.findByText('Seat A2 retired')).toBeVisible();
    expect(patches('/api/v1/admin/seats/102').map((request) => request.body)).toEqual([
      { active: false, version: 0 },
    ]);
    expect(within(seatRow('A2')).getByText('Retired')).toBeVisible();

    await user.click(within(seatRow('A2')).getByRole('button', { name: 'Reinstate seat A2' }));
    expect(await screen.findByText('Seat A2 is back in service')).toBeVisible();
    expect(patches('/api/v1/admin/seats/102').at(-1)?.body).toEqual({ active: true, version: 1 });
  });

  it('explains why a seat with a reservation in effect can’t be retired', async () => {
    addReservation({
      startTime: '2026-11-16T16:30:00Z',
      endTime: '2026-11-16T18:00:00Z',
      status: 'CHECKED_IN',
      checkedInAt: '2026-11-16T16:30:00Z',
    });
    const { user } = await openRoom();
    await user.click(within(seatRow('A1')).getByRole('button', { name: 'Retire seat A1' }));
    await user.click(within(screen.getByRole('dialog')).getByRole('button', { name: 'Retire seat' }));
    const alert = await within(screen.getByRole('region', { name: 'Seats' })).findByRole('alert');
    expect(alert).toHaveTextContent('Seat A1: The seat still has reservations');
    expect(alert).toHaveTextContent('no reservation was cancelled');
    expect(within(alert).getByRole('link', { name: 'See the reservations that block it' })).toHaveAttribute(
      'href',
      '/admin/reservations?status=CONFIRMED&status=CHECKED_IN&roomId=1&seatId=101&when=upcoming',
    );
    expect(within(seatRow('A1')).getByText('In service')).toBeVisible();
  });
});

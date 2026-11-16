import { fireEvent, screen, waitFor, within } from '@testing-library/react';
import { http } from 'msw';
import { beforeAll, beforeEach, describe, expect, it } from 'vitest';
import { BASE, changeRoomElsewhere, problem, requests, roomsInFake } from '../../test/fakeApi';
import { currentLocation, freezeTime, preloadAdminArea, renderApp } from '../../test/render';
import { server } from '../../test/server';

beforeAll(async () => {
  await preloadAdminArea();
});

function writes(method: 'POST' | 'PATCH') {
  return requests.filter(
    (request) => request.method === method && request.url.pathname.startsWith('/api/v1/admin/rooms'),
  );
}

function field(name: RegExp | string) {
  return screen.getByLabelText(name);
}

type User = ReturnType<typeof renderApp>['user'];

async function replace(user: User, element: HTMLElement, text: string) {
  await user.clear(element);
  if (text !== '') {
    await user.type(element, text);
  }
}

async function fillNewRoom(user: User) {
  await user.type(field(/^Code/), ' l2-q05 ');
  await user.type(field(/^Name/), 'West Reading Room');
  await user.type(field(/^Floor/), '2');
  await user.selectOptions(screen.getByRole('combobox', { name: 'Room type' }), 'QUIET');
  fireEvent.change(field(/^Opens at/), { target: { value: '09:00' } });
  fireEvent.change(field(/^Closes at/), { target: { value: '17:30' } });
  await user.click(screen.getByRole('checkbox', { name: 'Projector' }));
}

beforeEach(() => {
  freezeTime();
});

describe('creating a room', () => {
  it('checks the form before sending anything', async () => {
    const { user } = renderApp('/admin/rooms/new', { as: 'admin' });
    await user.click(await screen.findByRole('button', { name: 'Create room' }));
    expect(screen.getByRole('alert')).toHaveTextContent(
      'Some fields need attention: Code, Name, Floor, Room type.',
    );
    // The summary is at the top of the form: it's brought into view, with the focus.
    expect(screen.getByRole('alert').parentElement).toHaveFocus();
    expect(field(/^Code/)).toHaveAttribute('aria-invalid', 'true');
    expect(screen.getByText('Choose the room type.')).toBeVisible();
    fireEvent.change(field(/^Closes at/), { target: { value: '07:00' } });
    await user.click(screen.getByRole('button', { name: 'Create room' }));
    expect(screen.getByText('Close after opening: opening hours can’t cross midnight.')).toBeVisible();
    expect(writes('POST')).toHaveLength(0);
  });

  it('sends exactly the documented fields, as stored, then opens the new room with a confirmation', async () => {
    const { user } = renderApp('/admin/rooms/new', { as: 'admin' });
    await screen.findByRole('heading', { level: 1, name: 'New room' });
    expect(screen.getByRole('checkbox', { name: 'Active: open to students at once' })).not.toBeChecked();
    await fillNewRoom(user);
    await user.click(screen.getByRole('button', { name: 'Create room' }));

    expect(await screen.findByRole('heading', { level: 1, name: 'West Reading Room' })).toBeVisible();
    expect(currentLocation()).toBe('/admin/rooms/50');
    expect(writes('POST').map((request) => request.body)).toEqual([
      {
        code: 'L2-Q05',
        name: 'West Reading Room',
        floor: 2,
        roomType: 'QUIET',
        openingHours: { opensAt: '09:00', closesAt: '17:30' },
        amenities: ['PROJECTOR'],
        active: false,
      },
    ]);
    const toast = await screen.findByText('Room created');
    expect(toast.parentElement).toHaveTextContent('L2-Q05 is inactive: add its seats, then activate it.');
    expect(screen.getByRole('region', { name: 'Seats' })).toHaveTextContent('No seats yet');
  });

  it('creates once, however fast the button is pressed', async () => {
    const { user } = renderApp('/admin/rooms/new', { as: 'admin' });
    await screen.findByRole('heading', { level: 1, name: 'New room' });
    await fillNewRoom(user);
    const create = screen.getByRole('button', { name: 'Create room' });
    fireEvent.click(create);
    fireEvent.click(create);
    await screen.findByRole('heading', { level: 1, name: 'West Reading Room' });
    expect(writes('POST')).toHaveLength(1);
  });

  it('explains a code another room has, at the code', async () => {
    const { user } = renderApp('/admin/rooms/new', { as: 'admin' });
    await screen.findByRole('heading', { level: 1, name: 'New room' });
    await fillNewRoom(user);
    await replace(user, field(/^Code/), 'q01');
    await user.click(screen.getByRole('button', { name: 'Create room' }));
    expect(await screen.findByRole('alert')).toHaveTextContent('Room code in use');
    expect(screen.getByText('Another room already has this code.')).toBeVisible();
    expect(field(/^Code/)).toHaveAttribute('aria-invalid', 'true');
    expect(currentLocation()).toBe('/admin/rooms/new');
  });

  it('shows the server’s own field errors at their fields', async () => {
    server.use(
      http.post(`${BASE}/admin/rooms`, () =>
        problem(400, 'VALIDATION_FAILED', 'The request is invalid.', {
          fieldErrors: [
            { field: 'openingHours.closesAt', message: 'must be a whole minute, such as 08:00 or 21:30' },
          ],
        }),
      ),
    );
    const { user } = renderApp('/admin/rooms/new', { as: 'admin' });
    await screen.findByRole('heading', { level: 1, name: 'New room' });
    await fillNewRoom(user);
    await user.click(screen.getByRole('button', { name: 'Create room' }));
    expect(await screen.findByText('must be a whole minute, such as 08:00 or 21:30')).toBeVisible();
    expect(field(/^Closes at/)).toHaveAttribute('aria-invalid', 'true');
  });

  it('asks before leaving a form with something typed in it', async () => {
    const { user } = renderApp('/admin/rooms/new', { as: 'admin' });
    await screen.findByRole('heading', { level: 1, name: 'New room' });
    await user.type(field(/^Name/), 'Half-typed room');
    await user.click(screen.getByRole('link', { name: 'Cancel' }));
    const dialog = await screen.findByRole('dialog', { name: 'Leave without saving?' });
    expect(within(dialog).getByRole('button', { name: 'Stay on this page' })).toHaveFocus();
    await user.click(within(dialog).getByRole('button', { name: 'Stay on this page' }));
    expect(currentLocation()).toBe('/admin/rooms/new');
    expect(field(/^Name/)).toHaveValue('Half-typed room');
    await user.click(screen.getByRole('link', { name: 'Cancel' }));
    await user.click(await screen.findByRole('button', { name: 'Leave without saving' }));
    expect(await screen.findByRole('heading', { level: 1, name: 'Rooms' })).toBeVisible();
  });
});

describe('editing a room', () => {
  it('fills the form from the room, and sends only what changed, with the version', async () => {
    const { user } = renderApp('/admin/rooms/1/edit', { as: 'admin' });
    expect(await screen.findByRole('heading', { level: 1, name: 'Edit Quiet Study 1' })).toBeVisible();
    expect(screen.getByText(/Editing version 0\./)).toBeVisible();
    expect(field(/^Code/)).toHaveValue('Q01');
    expect(field(/^Floor/)).toHaveValue(1);
    expect(field(/^Opens at/)).toHaveValue('08:00');
    expect(screen.getByRole('checkbox', { name: 'Whiteboard' })).toBeChecked();
    expect(screen.queryByRole('checkbox', { name: /Active/ })).not.toBeInTheDocument();

    await replace(user, field(/^Name/), 'Quiet Study One');
    await user.click(screen.getByRole('button', { name: 'Save changes' }));

    expect(await screen.findByRole('heading', { level: 1, name: 'Quiet Study One' })).toBeVisible();
    expect(currentLocation()).toBe('/admin/rooms/1');
    expect(writes('PATCH').map((request) => request.body)).toEqual([{ name: 'Quiet Study One', version: 0 }]);
    expect((await screen.findByText('Room saved')).parentElement).toHaveTextContent(
      'Q01 is now at version 1.',
    );
    expect(screen.getByText('Version 1')).toBeVisible();
  });

  it('sends both opening times, every amenity, and "" to remove the description', async () => {
    const { user } = renderApp('/admin/rooms/1/edit', { as: 'admin' });
    await screen.findByRole('heading', { level: 1, name: 'Edit Quiet Study 1' });
    fireEvent.change(field(/^Closes at/), { target: { value: '21:00' } });
    await user.click(screen.getByRole('checkbox', { name: 'Monitor' }));
    await user.clear(field(/^Description/));
    await user.click(screen.getByRole('button', { name: 'Save changes' }));
    await screen.findByRole('heading', { level: 1, name: 'Quiet Study 1' });
    expect(writes('PATCH').map((request) => request.body)).toEqual([
      {
        description: '',
        openingHours: { opensAt: '08:00', closesAt: '21:00' },
        amenities: ['WHITEBOARD', 'MONITOR'],
        version: 0,
      },
    ]);
    expect(roomsInFake()[0]?.description).toBeNull();
  });

  it('sends nothing when nothing changed', async () => {
    const { user } = renderApp('/admin/rooms/1/edit', { as: 'admin' });
    await screen.findByRole('heading', { level: 1, name: 'Edit Quiet Study 1' });
    await replace(user, field(/^Code/), ' q01 ');
    await user.click(screen.getByRole('button', { name: 'Save changes' }));
    expect(screen.getByRole('status')).toHaveTextContent('Nothing to save');
    expect(writes('PATCH')).toHaveLength(0);
  });

  it('never overwrites a newer version: it explains the conflict, and loads the latest only when asked', async () => {
    const { user } = renderApp('/admin/rooms/1/edit', { as: 'admin' });
    await screen.findByRole('heading', { level: 1, name: 'Edit Quiet Study 1' });
    // Another administrator renames the room while this form is open.
    changeRoomElsewhere(1, { name: 'Renamed Elsewhere' });
    await replace(user, field(/^Floor/), '4');
    await user.click(screen.getByRole('button', { name: 'Save changes' }));

    const alert = await screen.findByRole('alert');
    expect(alert).toHaveTextContent('This room changed while you were editing');
    expect(alert).toHaveTextContent('after you opened version 0, so your changes weren’t saved');
    // Saving was at the bottom of the form; the explanation at its top is brought into view, with the focus.
    expect(alert.parentElement).toHaveFocus();
    await waitFor(() => {
      expect(alert).toHaveTextContent('The latest is version 1, with changes to: Name.');
    });
    expect(screen.getByRole('button', { name: 'Save changes' })).toBeDisabled();
    expect(field(/^Floor/)).toHaveValue(4);
    expect(roomsInFake()[0]?.floor).toBe(1);

    await user.click(within(alert).getByRole('button', { name: 'Load the latest version' }));
    expect(field(/^Name/)).toHaveValue('Renamed Elsewhere');
    expect(field(/^Floor/)).toHaveValue(1);
    expect(screen.getByText(/Editing version 1\./)).toBeVisible();

    await replace(user, field(/^Floor/), '4');
    await user.click(screen.getByRole('button', { name: 'Save changes' }));
    await screen.findByRole('heading', { level: 1, name: 'Renamed Elsewhere' });
    expect(writes('PATCH').map((request) => request.body)).toEqual([
      { floor: 4, version: 0 },
      { floor: 4, version: 1 },
    ]);
  });

  it('explains a new code another room already has', async () => {
    const { user } = renderApp('/admin/rooms/1/edit', { as: 'admin' });
    await screen.findByRole('heading', { level: 1, name: 'Edit Quiet Study 1' });
    await replace(user, field(/^Code/), 'G01');
    await user.click(screen.getByRole('button', { name: 'Save changes' }));
    expect(await screen.findByText('Another room already has this code.')).toBeVisible();
    expect(screen.getByRole('alert')).toHaveTextContent('Room code in use');
  });

  it('asks before leaving unsaved changes, through the sidebar too', async () => {
    const { user } = renderApp('/admin/rooms/1/edit', { as: 'admin' });
    await screen.findByRole('heading', { level: 1, name: 'Edit Quiet Study 1' });
    await replace(user, field(/^Name/), 'Unsaved name');
    const sidebar = screen.getByRole('navigation', { name: 'Administration' });
    await user.click(within(sidebar).getByRole('link', { name: 'Reservations' }));
    await user.click(await screen.findByRole('button', { name: 'Stay on this page' }));
    expect(currentLocation()).toBe('/admin/rooms/1/edit');
    await user.click(within(sidebar).getByRole('link', { name: 'Reservations' }));
    await user.click(await screen.findByRole('button', { name: 'Leave without saving' }));
    expect(await screen.findByRole('heading', { level: 1, name: 'Reservations' })).toBeVisible();
    expect(writes('PATCH')).toHaveLength(0);
  });
});

import { screen, waitFor, within } from '@testing-library/react';
import { beforeAll, beforeEach, describe, expect, it } from 'vitest';
import { searchAdminRooms } from '../../api/admin';
import { ApiError } from '../../api/ApiError';
import { sessionStore } from '../../auth/session';
import { ADMIN, ADMIN_PASSWORD, requests, setRole, STUDENT, STUDENT_PASSWORD } from '../../test/fakeApi';
import { currentLocation, freezeTime, preloadAdminArea, renderApp, signIn } from '../../test/render';

beforeAll(async () => {
  await preloadAdminArea();
});

function adminRequests() {
  return requests.filter((request) => request.url.pathname.startsWith('/api/v1/admin/'));
}

async function signInAs(user: ReturnType<typeof renderApp>['user'], email: string, password: string) {
  await user.type(screen.getByRole('textbox', { name: /Email/ }), email);
  await user.type(screen.getByLabelText(/^Password/), password);
  await user.click(screen.getByRole('button', { name: 'Sign in' }));
}

beforeEach(() => {
  freezeTime();
});

describe('signing in, by role', () => {
  it('takes an administrator to the admin overview', async () => {
    const { user } = renderApp('/login', { signedIn: false });
    await signInAs(user, ADMIN.email, ADMIN_PASSWORD);
    expect(await screen.findByRole('heading', { level: 1, name: 'Overview' })).toBeVisible();
    expect(currentLocation()).toBe('/admin');
  });

  it('takes a student to the student dashboard', async () => {
    const { user } = renderApp('/login', { signedIn: false });
    await signInAs(user, STUDENT.email, STUDENT_PASSWORD);
    expect(await screen.findByRole('heading', { level: 1, name: 'Good morning, Alex' })).toBeVisible();
    expect(currentLocation()).toBe('/');
  });

  it('brings an administrator back to the admin page that needed sign-in', async () => {
    const { user } = renderApp('/admin/reservations?status=CONFIRMED', { signedIn: false });
    expect(await screen.findByRole('heading', { level: 1, name: 'Sign in' })).toBeVisible();
    await signInAs(user, ADMIN.email, ADMIN_PASSWORD);
    expect(await screen.findByRole('heading', { level: 1, name: 'Reservations' })).toBeVisible();
    expect(currentLocation()).toBe('/admin/reservations?status=CONFIRMED');
  });
});

describe('the admin area', () => {
  it('sends a visitor without a session to sign in', async () => {
    renderApp('/admin/rooms', { signedIn: false });
    expect(await screen.findByRole('heading', { level: 1, name: 'Sign in' })).toBeVisible();
    expect(adminRequests()).toHaveLength(0);
  });

  it('isn’t shown to a student: the role is read again, then the student app says why', async () => {
    renderApp('/admin/rooms');
    expect(await screen.findByRole('heading', { level: 1, name: 'Good morning, Alex' })).toBeVisible();
    expect(currentLocation()).toBe('/');
    expect(screen.getByRole('alert')).toHaveTextContent('Administrators only');
    expect(requests.map((request) => request.url.pathname)).toContain('/api/v1/users/me');
    expect(adminRequests()).toHaveLength(0);
    expect(screen.queryByRole('link', { name: 'Administration' })).not.toBeInTheDocument();
  });

  it('opens for a student the server has made an administrator since signing in', async () => {
    setRole(STUDENT.id, 'ADMIN');
    renderApp('/admin');
    expect(await screen.findByRole('heading', { level: 1, name: 'Overview' })).toBeVisible();
    expect(sessionStore.getState().session?.user.role).toBe('ADMIN');
  });

  it('closes for an administrator demoted while signed in, at the server’s first refusal', async () => {
    const { user, queryClient } = renderApp('/admin/rooms', { as: 'admin' });
    expect(await screen.findByRole('heading', { level: 2, name: '3 rooms' })).toBeVisible();
    setRole(ADMIN.id, 'STUDENT');
    // The next admin request is refused (403): the account is read again, and the admin area closes.
    await user.selectOptions(screen.getByRole('combobox', { name: 'Status' }), 'inactive');
    expect(await screen.findByRole('heading', { level: 1, name: 'Good morning, Casey' })).toBeVisible();
    expect(currentLocation()).toBe('/');
    expect(screen.getByRole('alert')).toHaveTextContent('this account doesn’t have administrator access');
    expect(sessionStore.getState().session?.user.role).toBe('STUDENT');
    await waitFor(() => {
      expect(queryClient.getQueryCache().findAll({ queryKey: ['admin'] })).toHaveLength(0);
    });
    expect(adminRequests().at(-1)?.url.searchParams.get('active')).toBe('false');
  });

  it('is linked from the student app for administrators only', async () => {
    const { user } = renderApp('/', { as: 'admin' });
    const nav = await screen.findByRole('navigation', { name: 'Main' });
    await user.click(within(nav).getByRole('link', { name: 'Administration' }));
    expect(await screen.findByRole('heading', { level: 1, name: 'Overview' })).toBeVisible();
  });
});

describe('the admin API itself', () => {
  it('refuses a student’s token: the server is the authorization boundary', async () => {
    signIn(STUDENT);
    const failure = await searchAdminRooms({ amenities: [], page: 0, size: 10, sort: 'code,asc' }).catch(
      (error: unknown) => error,
    );
    expect(failure).toBeInstanceOf(ApiError);
    expect((failure as ApiError).status).toBe(403);
    expect((failure as ApiError).code).toBe('ACCESS_DENIED');
  });
});

describe('admin addresses', () => {
  it('don’t ask the server about an id that can’t be one', async () => {
    renderApp('/admin/rooms/12abc', { as: 'admin' });
    expect(await screen.findByRole('heading', { level: 1, name: 'Room not found' })).toBeVisible();
    expect(
      adminRequests().filter((request) => request.url.pathname.startsWith('/api/v1/admin/rooms/')),
    ).toHaveLength(0);
  });

  it('say so for a room that doesn’t exist', async () => {
    renderApp('/admin/rooms/999/edit', { as: 'admin' });
    expect(await screen.findByRole('heading', { level: 1, name: 'Room not found' })).toBeVisible();
  });

  it('show an unknown admin page as not found, inside the admin layout', async () => {
    renderApp('/admin/settings', { as: 'admin' });
    expect(await screen.findByRole('heading', { level: 1, name: 'Page not found' })).toBeVisible();
    expect(screen.getByRole('navigation', { name: 'Administration' })).toBeVisible();
  });
});

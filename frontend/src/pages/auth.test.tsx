import { screen, within } from '@testing-library/react';
import { http } from 'msw';
import { beforeEach, describe, expect, it } from 'vitest';
import { sessionStore } from '../auth/session';
import { BASE, problem, requests, STUDENT, STUDENT_PASSWORD, STUDENT_TOKEN } from '../test/fakeApi';
import { currentLocation, freezeTime, renderApp } from '../test/render';
import { server } from '../test/server';

beforeEach(() => {
  freezeTime();
});

async function signInThroughTheForm(user: ReturnType<typeof renderApp>['user'], password = STUDENT_PASSWORD) {
  await user.type(screen.getByRole('textbox', { name: /Email/ }), STUDENT.email);
  await user.type(screen.getByLabelText(/^Password/), password);
  await user.click(screen.getByRole('button', { name: 'Sign in' }));
}

describe('signing in', () => {
  it('asks for missing fields without calling the server', async () => {
    const { user } = renderApp('/login', { signedIn: false });
    await user.click(screen.getByRole('button', { name: 'Sign in' }));
    expect(screen.getByText('Enter your email address.')).toBeVisible();
    expect(screen.getByText('Enter your password.')).toBeVisible();
    expect(screen.getByRole('textbox', { name: /Email/ })).toHaveAttribute('aria-invalid', 'true');
    expect(requests).toHaveLength(0);
  });

  it('says so when the email or password is wrong, and stays on the page', async () => {
    const { user } = renderApp('/login', { signedIn: false });
    await signInThroughTheForm(user, 'not the password');
    const alert = await screen.findByRole('alert');
    expect(alert).toHaveTextContent('Sign-in failed');
    expect(alert).toHaveTextContent('The email or password is incorrect.');
    expect(currentLocation()).toBe('/login');
  });

  it('signs in, reads the account and opens the dashboard with the student’s name', async () => {
    const { user } = renderApp('/login', { signedIn: false });
    await signInThroughTheForm(user);
    expect(await screen.findByRole('heading', { level: 1, name: 'Good morning, Alex' })).toBeVisible();
    expect(currentLocation()).toBe('/');
    expect(requests.map((request) => request.url.pathname)).toContain('/api/v1/users/me');
  });

  it('brings the student back to the page that needed sign-in', async () => {
    const { user } = renderApp('/reservations?view=past', { signedIn: false });
    expect(await screen.findByRole('heading', { level: 1, name: 'Sign in' })).toBeVisible();
    await signInThroughTheForm(user);
    expect(await screen.findByRole('heading', { level: 1, name: 'My reservations' })).toBeVisible();
    expect(currentLocation()).toBe('/reservations?view=past');
  });

  it('keeps the token in memory only: no web storage, no cookie', async () => {
    const { user } = renderApp('/login', { signedIn: false });
    await signInThroughTheForm(user);
    await screen.findByRole('heading', { level: 1, name: 'Good morning, Alex' });
    expect(sessionStore.token()).toBe(STUDENT_TOKEN);
    expect(window.localStorage).toHaveLength(0);
    expect(window.sessionStorage).toHaveLength(0);
    expect(document.cookie).toBe('');
  });

  it.each(['//evil.example/phish', '/\\evil.example/phish', 'https://evil.example/phish'])(
    'never follows a return address to another site (%s)',
    async (from) => {
      const { user } = renderApp('/login', { signedIn: false, state: { from } });
      await signInThroughTheForm(user);
      expect(await screen.findByRole('heading', { level: 1, name: 'Good morning, Alex' })).toBeVisible();
      expect(currentLocation()).toBe('/');
    },
  );

  it('sends a signed-in student away from the sign-in page', async () => {
    renderApp('/login');
    expect(await screen.findByRole('heading', { level: 1, name: 'Good morning, Alex' })).toBeVisible();
  });
});

describe('protected pages', () => {
  it('send a visitor without a session to sign in', async () => {
    renderApp('/rooms', { signedIn: false });
    expect(await screen.findByRole('heading', { level: 1, name: 'Sign in' })).toBeVisible();
    expect(currentLocation()).toBe('/login');
  });

  it('end a session the server refuses (an expired or rejected token), and say so', async () => {
    server.use(
      http.get(`${BASE}/rooms`, () => problem(401, 'INVALID_ACCESS_TOKEN', 'The token has expired.')),
    );
    renderApp('/rooms');
    expect(await screen.findByRole('heading', { level: 1, name: 'Sign in' })).toBeVisible();
    expect(screen.getByRole('alert')).toHaveTextContent('Your session has ended');
    expect(sessionStore.getState().session).toBeNull();
  });

  it('sign out on request, with nothing of the account left behind', async () => {
    const { user, queryClient } = renderApp('/');
    await screen.findByRole('heading', { level: 1, name: 'Good morning, Alex' });
    await user.click(screen.getByRole('button', { name: 'Sign out' }));
    expect(await screen.findByRole('heading', { level: 1, name: 'Sign in' })).toBeVisible();
    expect(screen.getByRole('status')).toHaveTextContent('You’ve signed out.');
    expect(sessionStore.token()).toBeNull();
    expect(queryClient.getQueryCache().getAll()).toHaveLength(0);
  });
});

describe('registering', () => {
  async function fillIn(
    user: ReturnType<typeof renderApp>['user'],
    form: { name: string; email: string; password: string; confirm?: string },
  ) {
    await user.type(screen.getByRole('textbox', { name: /Full name/ }), form.name);
    await user.type(screen.getByRole('textbox', { name: /Email/ }), form.email);
    await user.type(screen.getByLabelText(/^Password/), form.password);
    await user.type(screen.getByLabelText(/^Confirm password/), form.confirm ?? form.password);
    await user.click(screen.getByRole('button', { name: 'Create account' }));
  }

  it('checks the form before sending it', async () => {
    const { user } = renderApp('/register', { signedIn: false });
    await fillIn(user, {
      name: 'Taylor Reed',
      email: 'taylor@university.edu',
      password: 'short',
      confirm: 'other',
    });
    expect(screen.getByText('Use at least 8 characters.')).toBeVisible();
    expect(screen.getByText('The passwords don’t match.')).toBeVisible();
    expect(requests).toHaveLength(0);
  });

  it('explains an email that’s already registered, with a way to sign in', async () => {
    const { user } = renderApp('/register', { signedIn: false });
    await fillIn(user, { name: 'Alex Again', email: STUDENT.email, password: 'a long passphrase' });
    const alert = await screen.findByRole('alert');
    expect(alert).toHaveTextContent('Email already registered');
    expect(within(alert).getByRole('link', { name: 'Sign in instead' })).toHaveAttribute('href', '/login');
    expect(screen.getByText('An account with this email already exists.')).toBeVisible();
  });

  it('shows the server’s own field errors next to the fields', async () => {
    server.use(
      http.post(`${BASE}/auth/register`, () =>
        problem(400, 'VALIDATION_FAILED', 'The request is invalid.', {
          fieldErrors: [
            {
              field: 'fullName',
              message: 'must not contain control characters, such as line breaks or tabs',
            },
          ],
        }),
      ),
    );
    const { user } = renderApp('/register', { signedIn: false });
    await fillIn(user, {
      name: 'Taylor Reed',
      email: 'taylor@university.edu',
      password: 'a long passphrase',
    });
    expect(
      await screen.findByText('must not contain control characters, such as line breaks or tabs'),
    ).toBeVisible();
    expect(screen.getByRole('textbox', { name: /Full name/ })).toHaveAttribute('aria-invalid', 'true');
  });

  it('registers exactly the documented fields, signs in and opens the dashboard', async () => {
    const { user } = renderApp('/register', { signedIn: false });
    await fillIn(user, {
      name: '  Taylor Reed ',
      email: 'Taylor@University.edu',
      password: 'a long passphrase',
    });
    expect(await screen.findByRole('heading', { level: 1, name: 'Good morning, Taylor' })).toBeVisible();
    const registration = requests.find((request) => request.url.pathname === '/api/v1/auth/register');
    expect(registration?.body).toEqual({
      email: 'Taylor@University.edu',
      password: 'a long passphrase',
      fullName: 'Taylor Reed',
    });
  });
});

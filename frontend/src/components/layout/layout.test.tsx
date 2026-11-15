import { screen, within } from '@testing-library/react';
import { describe, expect, it, vi } from 'vitest';
import { STUDENT } from '../../test/fakeApi';
import { currentLocation, freezeTime, renderApp } from '../../test/render';

describe('the signed-in layout', () => {
  it('starts with a skip link to the main content', async () => {
    const { user } = renderApp('/rooms');
    await screen.findByRole('heading', { level: 1, name: 'Browse rooms' });
    await user.tab();
    const skip = screen.getByRole('link', { name: 'Skip to main content' });
    expect(skip).toHaveFocus();
    expect(skip).toHaveAttribute('href', '#main');
    expect(screen.getByRole('main')).toHaveAttribute('id', 'main');
  });

  it('marks the current page in the navigation, and moves focus to the new page’s content', async () => {
    const { user } = renderApp('/');
    const nav = screen.getByRole('navigation', { name: 'Main' });
    expect(within(nav).getByRole('link', { name: 'Dashboard' })).toHaveAttribute('aria-current', 'page');
    await user.click(within(nav).getByRole('link', { name: 'My reservations' }));
    expect(await screen.findByRole('heading', { level: 1, name: 'My reservations' })).toBeVisible();
    expect(within(nav).getByRole('link', { name: 'My reservations' })).toHaveAttribute(
      'aria-current',
      'page',
    );
    expect(within(nav).getByRole('link', { name: 'Dashboard' })).not.toHaveAttribute('aria-current');
    expect(screen.getByRole('main')).toHaveFocus();
    expect(document.title).toBe('My reservations · Study Rooms');
  });

  it('starts a new page at its top, and focuses it without scrolling it under the header', async () => {
    const scrollTo = vi.spyOn(window, 'scrollTo');
    const focus = vi.spyOn(HTMLElement.prototype, 'focus');
    const { user } = renderApp('/');
    await screen.findByRole('heading', { level: 1 });
    expect(scrollTo).not.toHaveBeenCalled();
    await user.click(
      within(screen.getByRole('navigation', { name: 'Main' })).getByRole('link', { name: 'Browse rooms' }),
    );
    expect(scrollTo).toHaveBeenCalledWith({ top: 0 });
    const mainFocus = focus.mock.contexts.findIndex((element) => element === screen.getByRole('main'));
    expect(mainFocus).toBeGreaterThanOrEqual(0);
    expect(focus.mock.calls[mainFocus]).toEqual([{ preventScroll: true }]);
  });

  it('opens and closes the small-screen menu, announcing its state', async () => {
    const { user } = renderApp('/');
    const menu = screen.getByRole('button', { name: 'Menu' });
    expect(menu).toHaveAttribute('aria-expanded', 'false');
    expect(menu).toHaveAttribute('aria-controls', 'primary-navigation');
    await user.click(menu);
    expect(menu).toHaveAttribute('aria-expanded', 'true');
    const nav = screen.getByRole('navigation', { name: 'Main' });
    await user.click(within(nav).getByRole('link', { name: 'Browse rooms' }));
    expect(menu).toHaveAttribute('aria-expanded', 'false');
    expect(currentLocation()).toBe('/rooms');
  });

  it('offers students’ pages only: no administration', async () => {
    renderApp('/');
    await screen.findByRole('heading', { level: 1 });
    const links = screen.getAllByRole('link').map((link) => link.getAttribute('href'));
    expect(links.some((href) => href?.includes('admin') === true)).toBe(false);
    expect(screen.queryByText(/admin/i)).not.toBeInTheDocument();
  });

  it('shows an unknown address as not found, inside the layout', async () => {
    renderApp('/no-such-page');
    expect(await screen.findByRole('heading', { level: 1, name: 'Page not found' })).toBeVisible();
    expect(screen.getByRole('navigation', { name: 'Main' })).toBeVisible();
  });
});

describe('the profile page', () => {
  it('shows the account as the server has it, and the session’s end', async () => {
    freezeTime();
    renderApp('/profile');
    const account = await screen.findByRole('region', { name: 'Account' });
    expect(await within(account).findByText(STUDENT.email)).toBeVisible();
    expect(account).toHaveTextContent('NameAlex Morgan');
    expect(account).toHaveTextContent('Account typeStudent');
    const session = screen.getByRole('region', { name: 'Session' });
    expect(session).toHaveTextContent('Signed in until Nov 16, 2026, 10:00 AM PST.');
    expect(session).toHaveTextContent('reloading or closing the tab signs you out');
  });

  it('signs out', async () => {
    const { user } = renderApp('/profile');
    const session = await screen.findByRole('region', { name: 'Session' });
    await user.click(within(session).getByRole('button', { name: 'Sign out' }));
    expect(await screen.findByRole('heading', { level: 1, name: 'Sign in' })).toBeVisible();
  });
});

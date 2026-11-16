import { screen, waitFor, within } from '@testing-library/react';
import { beforeAll, describe, expect, it, vi } from 'vitest';
import { ADMIN } from '../../test/fakeApi';
import { currentLocation, preloadAdminArea, renderApp } from '../../test/render';

beforeAll(async () => {
  await preloadAdminArea();
});

describe('the admin layout', () => {
  it('starts with a skip link to the main content', async () => {
    const { user } = renderApp('/admin', { as: 'admin' });
    await screen.findByRole('heading', { level: 1, name: 'Overview' });
    await user.tab();
    const skip = screen.getByRole('link', { name: 'Skip to main content' });
    expect(skip).toHaveFocus();
    expect(skip).toHaveAttribute('href', '#admin-main');
    expect(screen.getByRole('main')).toHaveAttribute('id', 'admin-main');
  });

  it('marks the current section in the sidebar, and starts a new page at its top with the focus on it', async () => {
    const scrollTo = vi.spyOn(window, 'scrollTo');
    const { user } = renderApp('/admin', { as: 'admin' });
    await screen.findByRole('heading', { level: 1, name: 'Overview' });
    const sidebar = screen.getByRole('navigation', { name: 'Administration' });
    expect(within(sidebar).getByRole('link', { name: 'Overview' })).toHaveAttribute('aria-current', 'page');
    await user.click(within(sidebar).getByRole('link', { name: 'Rooms' }));
    expect(await screen.findByRole('heading', { level: 1, name: 'Rooms' })).toBeVisible();
    expect(within(sidebar).getByRole('link', { name: 'Rooms' })).toHaveAttribute('aria-current', 'page');
    expect(within(sidebar).getByRole('link', { name: 'Overview' })).not.toHaveAttribute('aria-current');
    expect(screen.getByRole('main')).toHaveFocus();
    expect(scrollTo).toHaveBeenCalledWith({ top: 0 });
    expect(document.title).toBe('Rooms · Administration · Study Rooms');
  });

  it('shows where a page sits, with breadcrumbs back up', async () => {
    renderApp('/admin/rooms/1', { as: 'admin' });
    await screen.findByRole('heading', { level: 1, name: 'Quiet Study 1' });
    const crumbs = screen.getByRole('navigation', { name: 'Breadcrumb' });
    expect(within(crumbs).getByRole('link', { name: 'Rooms' })).toHaveAttribute('href', '/admin/rooms');
    expect(within(crumbs).getByText('Q01')).toHaveAttribute('aria-current', 'page');
  });

  it('opens and closes its menu on small screens, announcing its state', async () => {
    const { user } = renderApp('/admin', { as: 'admin' });
    await screen.findByRole('heading', { level: 1, name: 'Overview' });
    const menu = screen.getByRole('button', { name: 'Menu' });
    expect(menu).toHaveAttribute('aria-expanded', 'false');
    expect(menu).toHaveAttribute('aria-controls', 'admin-navigation');
    await user.click(menu);
    expect(menu).toHaveAttribute('aria-expanded', 'true');
    await user.click(
      within(screen.getByRole('navigation', { name: 'Administration' })).getByRole('link', {
        name: 'Reservations',
      }),
    );
    expect(menu).toHaveAttribute('aria-expanded', 'false');
    await waitFor(() => {
      expect(currentLocation()).toBe('/admin/reservations');
    });
  });

  it('shows who is signed in, links back to the student app, and signs out', async () => {
    const { user } = renderApp('/admin', { as: 'admin' });
    await screen.findByRole('heading', { level: 1, name: 'Overview' });
    expect(screen.getByText(ADMIN.fullName).parentElement).toHaveTextContent(
      `${ADMIN.fullName}Administrator`,
    );
    expect(screen.getByRole('link', { name: 'Student view' })).toHaveAttribute('href', '/');
    await user.click(screen.getByRole('button', { name: 'Sign out' }));
    expect(await screen.findByRole('heading', { level: 1, name: 'Sign in' })).toBeVisible();
  });
});

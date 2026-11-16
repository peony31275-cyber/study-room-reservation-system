import { Suspense, useRef, useState } from 'react';
import { Link, NavLink, Outlet, useNavigate } from 'react-router';
import { useAuth } from '../../auth/authContext';
import { bookingRules } from '../../config';
import { usePageFocus } from '../../hooks/usePageFocus';
import { LoadingState } from '../ui/feedback';
import { Icon, type IconName } from '../ui/Icon';
import { NotificationsProvider } from '../ui/Notifications';
import styles from './AdminLayout.module.css';
import { Logo } from './Logo';

const NAVIGATION: readonly { to: string; label: string; icon: IconName; end: boolean }[] = [
  { to: '/admin', label: 'Overview', icon: 'grid', end: true },
  { to: '/admin/rooms', label: 'Rooms', icon: 'door', end: false },
  { to: '/admin/reservations', label: 'Reservations', icon: 'list', end: false },
];

/**
 * The administrators' layout: a top bar with the account, a sidebar with the admin pages (a menu on small
 * screens), and the page. The same product as the student app, in its colours; nothing here grants
 * anything: the server refuses every admin endpoint to anyone but an administrator.
 */
export function AdminLayout() {
  const { user, signOut } = useAuth();
  const navigate = useNavigate();
  const [menuOpen, setMenuOpen] = useState(false);
  const mainRef = useRef<HTMLElement>(null);
  usePageFocus(mainRef);

  const closeMenu = () => {
    setMenuOpen(false);
  };

  const handleSignOut = () => {
    closeMenu();
    signOut();
    void navigate('/login', { replace: true });
  };

  return (
    <NotificationsProvider>
      <div className={styles.shell}>
        <a className="skip-link" href="#admin-main">
          Skip to main content
        </a>
        <header className={styles.topbar}>
          <button
            type="button"
            className={styles.menuButton}
            aria-expanded={menuOpen}
            aria-controls="admin-navigation"
            onClick={() => {
              setMenuOpen((open) => !open);
            }}
          >
            <Icon name={menuOpen ? 'x' : 'menu'} />
            <span className="visually-hidden">Menu</span>
          </button>
          <Link to="/admin" className={styles.brand} onClick={closeMenu}>
            <Logo />
            <span className={styles.brandText}>
              <span className={styles.brandName}>Study Rooms</span>
              <span className={styles.brandSub}>Administration</span>
            </span>
          </Link>
          <div className={styles.account}>
            <span className={styles.who}>
              <span className={styles.avatar} aria-hidden="true">
                {user?.fullName.trim().charAt(0).toUpperCase() ?? '?'}
              </span>
              <span className={styles.whoText}>
                <span className={styles.name}>{user?.fullName}</span>
                <span className={styles.role}>Administrator</span>
              </span>
            </span>
            <button type="button" className={styles.signOut} onClick={handleSignOut}>
              <Icon name="logout" size={18} />
              Sign out
            </button>
          </div>
        </header>
        <div className={styles.body}>
          <nav
            id="admin-navigation"
            aria-label="Administration"
            className={menuOpen ? `${styles.sidebar} ${styles.sidebarOpen}` : styles.sidebar}
          >
            <ul className={styles.navList}>
              {NAVIGATION.map((item) => (
                <li key={item.to}>
                  <NavLink
                    to={item.to}
                    end={item.end}
                    onClick={closeMenu}
                    className={({ isActive }) =>
                      isActive ? `${styles.navLink} ${styles.active}` : styles.navLink
                    }
                  >
                    <Icon name={item.icon} size={18} />
                    {item.label}
                  </NavLink>
                </li>
              ))}
            </ul>
            <div className={styles.sidebarFooter}>
              <Link to="/" className={styles.navLink} onClick={closeMenu}>
                <Icon name="arrowLeft" size={18} />
                Student view
              </Link>
              <p className={styles.zone}>Times in library time ({bookingRules.timeZone.replace('_', ' ')})</p>
            </div>
          </nav>
          <main id="admin-main" ref={mainRef} tabIndex={-1} className={styles.main}>
            <Suspense fallback={<LoadingState label="Loading…" />}>
              <Outlet />
            </Suspense>
          </main>
        </div>
      </div>
    </NotificationsProvider>
  );
}

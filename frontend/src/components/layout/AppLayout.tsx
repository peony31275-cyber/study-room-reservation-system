import { useRef, useState } from 'react';
import { Link, NavLink, Outlet, useLocation, useNavigate } from 'react-router';
import { useAuth } from '../../auth/authContext';
import type { StudentNoticeState } from '../../auth/routeGuards';
import { bookingRules } from '../../config';
import { usePageFocus } from '../../hooks/usePageFocus';
import { Alert } from '../ui/feedback';
import { Icon } from '../ui/Icon';
import styles from './AppLayout.module.css';
import { Logo } from './Logo';

const NAVIGATION = [
  { to: '/', label: 'Dashboard', icon: 'home', end: true },
  { to: '/rooms', label: 'Browse rooms', icon: 'door', end: false },
  { to: '/reservations', label: 'My reservations', icon: 'list', end: false },
] as const;

/**
 * The signed-in layout of the student app: header with the navigation (a menu on small screens), the page,
 * and a footer that says which time zone the times are in. It offers students' pages; an administrator
 * also gets a link to the admin area, which the server would refuse anyone else.
 */
export function AppLayout() {
  const { user, signOut } = useAuth();
  const navigate = useNavigate();
  const location = useLocation();
  const [menuOpen, setMenuOpen] = useState(false);
  const mainRef = useRef<HTMLElement>(null);
  usePageFocus(mainRef);
  const notice = (location.state as Partial<StudentNoticeState> | null)?.notice;

  const closeMenu = () => {
    setMenuOpen(false);
  };

  const handleSignOut = () => {
    closeMenu();
    signOut();
    void navigate('/login', { replace: true });
  };

  return (
    <div className={styles.shell}>
      <a className="skip-link" href="#main">
        Skip to main content
      </a>
      <header className={styles.header}>
        <div className={styles.headerInner}>
          <Link to="/" className={styles.brand} onClick={closeMenu}>
            <Logo />
            <span className={styles.brandText}>
              <span className={styles.brandName}>Study Rooms</span>
              <span className={styles.brandSub}>University Library</span>
            </span>
          </Link>
          <button
            type="button"
            className={styles.menuButton}
            aria-expanded={menuOpen}
            aria-controls="primary-navigation"
            onClick={() => {
              setMenuOpen((open) => !open);
            }}
          >
            <Icon name={menuOpen ? 'x' : 'menu'} />
            <span className="visually-hidden">Menu</span>
          </button>
          <nav
            id="primary-navigation"
            aria-label="Main"
            className={menuOpen ? `${styles.nav} ${styles.navOpen}` : styles.nav}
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
              {user?.role === 'ADMIN' && (
                <li>
                  <NavLink
                    to="/admin"
                    onClick={closeMenu}
                    className={({ isActive }) =>
                      isActive ? `${styles.navLink} ${styles.active}` : styles.navLink
                    }
                  >
                    <Icon name="shield" size={18} />
                    Administration
                  </NavLink>
                </li>
              )}
            </ul>
            <div className={styles.account}>
              <NavLink
                to="/profile"
                onClick={closeMenu}
                className={({ isActive }) =>
                  isActive ? `${styles.profile} ${styles.active}` : styles.profile
                }
              >
                <span className={styles.avatar} aria-hidden="true">
                  {user?.fullName.trim().charAt(0).toUpperCase() ?? '?'}
                </span>
                <span className={styles.profileName}>{user?.fullName}</span>
              </NavLink>
              <button type="button" className={styles.signOut} onClick={handleSignOut}>
                <Icon name="logout" size={18} />
                Sign out
              </button>
            </div>
          </nav>
        </div>
      </header>
      <main id="main" ref={mainRef} tabIndex={-1} className={styles.main}>
        {notice === 'admin-only' && (
          <div className={styles.notice}>
            <Alert tone="warning" title="Administrators only">
              The admin area is for library administrators, and this account doesn’t have administrator
              access.
            </Alert>
          </div>
        )}
        <Outlet />
      </main>
      <footer className={styles.footer}>
        <p>
          University Library study rooms. All times are library time (
          {bookingRules.timeZone.replace('_', ' ')}).
        </p>
      </footer>
    </div>
  );
}

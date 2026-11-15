import type { ReactNode } from 'react';
import { bookingRules } from '../../config';
import { Icon } from '../ui/Icon';
import styles from './AuthLayout.module.css';
import { Logo } from './Logo';

interface AuthLayoutProps {
  readonly title: string;
  readonly subtitle: ReactNode;
  readonly children: ReactNode;
}

/** Sign-in and registration: the app's promise on one side, the form on the other (stacked on phones). */
export function AuthLayout({ title, subtitle, children }: AuthLayoutProps) {
  return (
    <div className={styles.page}>
      <aside className={styles.brandPanel}>
        <div className={styles.brand}>
          <Logo size={40} />
          <div>
            <p className={styles.brandName}>Study Rooms</p>
            <p className={styles.brandSub}>University Library</p>
          </div>
        </div>
        <p className={styles.tagline}>Find a seat to focus. Reserve it in seconds.</p>
        <ul className={styles.points}>
          <li>
            <Icon name="seat" />
            See which seats are free in every study room, for the time you want.
          </li>
          <li>
            <Icon name="calendar" />
            Book up to {bookingRules.horizonDays} days ahead, in {bookingRules.slotMinutes}-minute steps.
          </li>
          <li>
            <Icon name="checkCircle" />
            Check in when you arrive; cancel if your plans change.
          </li>
        </ul>
      </aside>
      <main className={styles.formArea}>
        <div className={styles.card}>
          <h1>{title}</h1>
          <p className={styles.subtitle}>{subtitle}</p>
          {children}
        </div>
      </main>
    </div>
  );
}

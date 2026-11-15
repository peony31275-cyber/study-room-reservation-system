import { useState } from 'react';
import { Temporal } from 'temporal-polyfill';
import { useMyReservationsQuery } from '../api/queries';
import type { Reservation } from '../api/types';
import { useAuth } from '../auth/authContext';
import { ButtonLink } from '../components/ui/Button';
import { EmptyState, ErrorState, LoadingState } from '../components/ui/feedback';
import { Icon } from '../components/ui/Icon';
import { Card, CardHeader, PageHeader } from '../components/ui/layout';
import { bookingRules } from '../config';
import { ReservationActions } from '../features/reservations/ReservationActions';
import { ReservationSummary } from '../features/reservations/ReservationSummary';
import { timed } from '../features/reservations/status';
import { useDocumentTitle } from '../hooks/useDocumentTitle';
import { useNow } from '../hooks/useNow';
import { formatLongDate } from '../time/format';
import { now as currentInstant, toApiTimestamp, todayInLibrary } from '../time/libraryTime';
import styles from './Page.module.css';

function greeting(at: Temporal.Instant): string {
  const hour = at.toZonedDateTimeISO(bookingRules.timeZone).hour;
  return hour < 12 ? 'Good morning' : hour < 18 ? 'Good afternoon' : 'Good evening';
}

function isUnderway(reservation: Reservation, at: Temporal.Instant): boolean {
  const { start, end } = timed(reservation);
  return Temporal.Instant.compare(start, at) <= 0 && Temporal.Instant.compare(at, end) < 0;
}

/**
 * The student's overview, from their real reservations: what's happening now, what's coming, and how many
 * of their allowed reservations are in use. Nothing here is invented: every number comes from the API.
 */
export function DashboardPage() {
  useDocumentTitle('Dashboard');
  const { user } = useAuth();
  const now = useNow(30_000);
  // "From now" is fixed when the page opens: a moving bound would refetch on every tick.
  const [from] = useState(() => toApiTimestamp(currentInstant().toZonedDateTimeISO(bookingRules.timeZone)));
  const active = useMyReservationsQuery({
    statuses: ['CONFIRMED', 'CHECKED_IN'],
    from,
    page: 0,
    size: 20,
    sort: 'startTime,asc',
  });

  const reservations = active.data?.content ?? [];
  const underway = reservations.filter((reservation) => isUnderway(reservation, now));
  const upcoming = reservations.filter((reservation) => !isUnderway(reservation, now)).slice(0, 5);
  const inUse = active.data?.totalElements ?? 0;
  const firstName = user?.fullName.trim().split(/\s+/)[0] ?? '';

  return (
    <>
      <PageHeader
        eyebrow={formatLongDate(todayInLibrary(now))}
        title={`${greeting(now)}, ${firstName}`}
        description="Your study seats at a glance."
        actions={
          <ButtonLink to="/rooms" variant="primary" icon={<Icon name="search" size={18} />}>
            Find a seat
          </ButtonLink>
        }
      />
      <div className={styles.withSidebar}>
        <div className={styles.stack}>
          {active.isPending && <LoadingState label="Loading your reservations…" />}
          {active.isError && (
            <ErrorState
              error={active.error}
              onRetry={() => void active.refetch()}
              retrying={active.isFetching}
            />
          )}
          {active.isSuccess && underway.length > 0 && (
            <Card as="section" aria-labelledby="now-heading">
              <CardHeader titleId="now-heading" title="Happening now" />
              <ul className={styles.list}>
                {underway.map((reservation) => (
                  <li key={reservation.id}>
                    <ReservationSummary
                      reservation={reservation}
                      actions={<ReservationActions reservation={reservation} now={now} compact />}
                    />
                  </li>
                ))}
              </ul>
            </Card>
          )}
          {active.isSuccess && (
            <Card as="section" aria-labelledby="upcoming-heading">
              <CardHeader
                titleId="upcoming-heading"
                title="Upcoming"
                actions={
                  <ButtonLink to="/reservations" variant="ghost" size="sm">
                    All reservations
                  </ButtonLink>
                }
              />
              {upcoming.length === 0 ? (
                <EmptyState
                  icon="calendar"
                  title="No upcoming reservations"
                  action={
                    <ButtonLink to="/rooms" variant="primary">
                      Browse rooms
                    </ButtonLink>
                  }
                >
                  Find a room, pick a time and reserve a seat: it takes under a minute.
                </EmptyState>
              ) : (
                <ul className={styles.list}>
                  {upcoming.map((reservation) => (
                    <li key={reservation.id}>
                      <ReservationSummary
                        reservation={reservation}
                        actions={<ReservationActions reservation={reservation} now={now} compact />}
                      />
                    </li>
                  ))}
                </ul>
              )}
            </Card>
          )}
        </div>
        <aside className={styles.stack} aria-label="Summary">
          <Card>
            <CardHeader title="Your reservations" level={2} />
            {active.isSuccess ? (
              <>
                <p className={styles.stat}>
                  <span className={styles.statValue}>{inUse}</span>
                  <span className={styles.muted}>
                    of {bookingRules.maxActiveReservations} reservations in use (confirmed or checked in, not
                    ended)
                  </span>
                </p>
                <div className={styles.meter} aria-hidden="true">
                  <div
                    className={styles.meterFill}
                    style={{
                      width: `${String(Math.min(100, (inUse / bookingRules.maxActiveReservations) * 100))}%`,
                    }}
                  />
                </div>
              </>
            ) : (
              <p className={styles.muted}>—</p>
            )}
          </Card>
          <Card>
            <CardHeader title="Quick links" level={2} />
            <div className={styles.quickLinks}>
              <ButtonLink to="/rooms" icon={<Icon name="door" size={18} />} fullWidth>
                Browse rooms
              </ButtonLink>
              <ButtonLink to="/reservations" icon={<Icon name="list" size={18} />} fullWidth>
                My reservations
              </ButtonLink>
              <ButtonLink to="/profile" icon={<Icon name="user" size={18} />} fullWidth>
                Profile
              </ButtonLink>
            </div>
          </Card>
        </aside>
      </div>
    </>
  );
}

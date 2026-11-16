import { useQueryClient } from '@tanstack/react-query';
import { useState, type ReactNode } from 'react';
import { Link } from 'react-router';
import { Temporal } from 'temporal-polyfill';
import {
  adminKeys,
  useAdminReservationCountsQuery,
  useAdminRoomCountQuery,
  useAllAdminRoomsQuery,
  type ReservationCountFilter,
} from '../../api/adminQueries';
import { RESERVATION_STATUSES, type ReservationStatus } from '../../api/types';
import { Breadcrumbs } from '../../components/ui/Breadcrumbs';
import { Button, ButtonLink } from '../../components/ui/Button';
import { Icon } from '../../components/ui/Icon';
import { Card, CardHeader, PageHeader } from '../../components/ui/layout';
import { bookingRules } from '../../config';
import { StatusBadge } from '../../features/reservations/StatusBadge';
import { STATUS_META } from '../../features/reservations/status';
import { useDocumentTitle } from '../../hooks/useDocumentTitle';
import { formatLongDate, formatTime } from '../../time/format';
import { atLibraryTime, now as currentInstant, toApiTimestamp, todayInLibrary } from '../../time/libraryTime';
import styles from './Admin.module.css';

/** The instants the counts are taken at: now, and today's bounds in the library's time zone. */
interface CountWindow {
  readonly at: Temporal.Instant;
  readonly now: string;
  readonly todayStart: string;
  readonly tomorrowStart: string;
}

function windowAt(at: Temporal.Instant): CountWindow {
  const today = todayInLibrary(at);
  const midnight = new Temporal.PlainTime(0, 0);
  return {
    at,
    now: toApiTimestamp(at.toZonedDateTimeISO(bookingRules.timeZone)),
    todayStart: toApiTimestamp(atLibraryTime(today, midnight)),
    tomorrowStart: toApiTimestamp(atLibraryTime(today.add({ days: 1 }), midnight)),
  };
}

interface CountState {
  readonly isPending: boolean;
  readonly isError: boolean;
  readonly data?: number | undefined;
}

/** A number from the API, or says it's loading or couldn't be read: never a made-up value. */
function shown(query: CountState): ReactNode {
  if (query.isPending) {
    return <span className={styles.statUnavailable}>Loading…</span>;
  }
  if (query.isError || query.data === undefined) {
    return <span className={styles.statUnavailable}>Unavailable</span>;
  }
  return query.data.toLocaleString('en-US');
}

function StatCard(props: {
  readonly id: string;
  readonly label: string;
  readonly value: ReactNode;
  readonly detail?: ReactNode;
  readonly links?: ReactNode;
}) {
  return (
    <Card as="section" aria-labelledby={props.id}>
      <div className={styles.stat}>
        <h2 id={props.id} className={styles.statLabel}>
          {props.label}
        </h2>
        <p className={styles.statValue}>{props.value}</p>
        {props.detail !== undefined && <p className={styles.statDetail}>{props.detail}</p>}
        {props.links !== undefined && <div className={styles.statLinks}>{props.links}</div>}
      </div>
    </Card>
  );
}

const IN_EFFECT: readonly ReservationStatus[] = ['CONFIRMED', 'CHECKED_IN'];
const NOT_CANCELLED: readonly ReservationStatus[] = ['CONFIRMED', 'CHECKED_IN', 'COMPLETED', 'NO_SHOW'];

/**
 * The administrators' overview, from the admin API only: room counts from two one-row searches (their
 * totals), seat totals over every room (paged through, 50 at a time), and reservation counts, each a
 * one-row search read for its total. Nothing is estimated: a number that couldn't be read says so.
 */
export function AdminOverviewPage() {
  useDocumentTitle('Administration');
  const queryClient = useQueryClient();
  const [counted, setCounted] = useState(() => windowAt(currentInstant()));

  const activeRooms = useAdminRoomCountQuery(true);
  const inactiveRooms = useAdminRoomCountQuery(false);
  const allRooms = useAllAdminRoomsQuery();

  const filters: ReservationCountFilter[] = [
    ...RESERVATION_STATUSES.map((status) => ({ statuses: [status] })),
    { statuses: IN_EFFECT, from: counted.now },
    { statuses: NOT_CANCELLED, from: counted.todayStart, to: counted.tomorrowStart },
  ];
  const counts = useAdminReservationCountsQuery(filters);
  const byStatus = RESERVATION_STATUSES.map((status, index) => ({ status, query: counts[index] }));
  const inEffect = counts[RESERVATION_STATUSES.length];
  const today = counts[RESERVATION_STATUSES.length + 1];

  const roomTotal: CountState = {
    isPending: activeRooms.isPending || inactiveRooms.isPending,
    isError: activeRooms.isError || inactiveRooms.isError,
    data:
      activeRooms.data === undefined || inactiveRooms.data === undefined
        ? undefined
        : activeRooms.data + inactiveRooms.data,
  };

  const seats = allRooms.data;
  const seatTotals =
    seats?.complete === true
      ? {
          inService: seats.rooms.reduce((sum, room) => sum + room.activeSeats, 0),
          all: seats.rooms.reduce((sum, room) => sum + room.totalSeats, 0),
          bookable: seats.rooms
            .filter((room) => room.active)
            .reduce((sum, room) => sum + room.activeSeats, 0),
        }
      : null;

  const statusTotal = byStatus.every(({ query }) => query?.data !== undefined)
    ? byStatus.reduce((sum, { query }) => sum + (query?.data ?? 0), 0)
    : null;

  const refresh = () => {
    setCounted(windowAt(currentInstant()));
    void queryClient.invalidateQueries({ queryKey: adminKeys.all });
  };

  const zoned = counted.at.toZonedDateTimeISO(bookingRules.timeZone);
  return (
    <>
      <PageHeader
        eyebrow={<Breadcrumbs items={[{ label: 'Administration' }]} />}
        title="Overview"
        description={`The library’s rooms, seats and reservations on ${formatLongDate(todayInLibrary(counted.at))}.`}
        actions={
          <>
            <Button variant="secondary" icon={<Icon name="refresh" size={18} />} onClick={refresh}>
              Refresh
            </Button>
            <ButtonLink to="/admin/rooms/new" variant="primary" icon={<Icon name="plus" size={18} />}>
              Add a room
            </ButtonLink>
          </>
        }
      />
      <div className={styles.statGrid}>
        <StatCard
          id="stat-rooms"
          label="Rooms"
          value={shown(roomTotal)}
          detail={
            activeRooms.data !== undefined && inactiveRooms.data !== undefined
              ? `${String(activeRooms.data)} active, open to students · ${String(inactiveRooms.data)} inactive`
              : undefined
          }
          links={
            <>
              <Link to="/admin/rooms">Manage rooms</Link>
              <Link to="/admin/rooms?status=inactive">Inactive rooms</Link>
            </>
          }
        />
        <StatCard
          id="stat-seats"
          label="Seats in service"
          value={
            allRooms.isPending ? (
              <span className={styles.statUnavailable}>Loading…</span>
            ) : seatTotals === null ? (
              <span className={styles.statUnavailable}>Unavailable</span>
            ) : (
              seatTotals.inService.toLocaleString('en-US')
            )
          }
          detail={
            seatTotals !== null
              ? `${String(seatTotals.all - seatTotals.inService)} retired · ${String(seatTotals.bookable)} in active rooms, bookable by students`
              : seats?.complete === false
                ? `Too many rooms (${String(seats.total)}) to total here.`
                : undefined
          }
        />
        <StatCard
          id="stat-in-effect"
          label="Reservations in effect"
          value={inEffect === undefined ? null : shown(inEffect)}
          detail="Confirmed or checked in, and not ended."
          links={
            <Link to="/admin/reservations?status=CONFIRMED&status=CHECKED_IN&when=upcoming">View them</Link>
          }
        />
        <StatCard
          id="stat-today"
          label="Reservations today"
          value={today === undefined ? null : shown(today)}
          detail="Overlapping today in library time; cancelled ones aren’t counted."
          links={<Link to="/admin/reservations?when=today">View today’s</Link>}
        />
      </div>
      <Card as="section" aria-labelledby="status-heading" style={{ marginTop: 'var(--space-5)' }}>
        <CardHeader
          titleId="status-heading"
          title="Reservations by status"
          description={
            statusTotal === null
              ? 'Every reservation so far, by its current status.'
              : `Every reservation so far, by its current status: ${statusTotal.toLocaleString('en-US')} in all.`
          }
          actions={
            <ButtonLink to="/admin/reservations" variant="ghost" size="sm">
              All reservations
            </ButtonLink>
          }
        />
        <ul className={styles.statusList}>
          {byStatus.map(({ status, query }) => {
            const count = query?.data;
            const share =
              count === undefined || statusTotal === null || statusTotal === 0 ? 0 : count / statusTotal;
            return (
              <li key={status} className={styles.statusRow}>
                <span>
                  <StatusBadge status={status} />
                </span>
                <span className={styles.bar} aria-hidden="true">
                  <span className={styles.barFill} style={{ width: `${String(Math.round(share * 100))}%` }} />
                </span>
                <span className={styles.statusCount}>
                  {query === undefined ? '' : shown(query)}
                  <span className="visually-hidden"> {STATUS_META[status].label.toLowerCase()}</span>
                </span>
              </li>
            );
          })}
        </ul>
      </Card>
      <p className={styles.asOf} style={{ marginTop: 'var(--space-4)' }}>
        <Icon name="clock" size={16} />
        <span>
          Counted at {formatTime(zoned)} library time from the administrators’ API. Refresh to count again.
        </span>
      </p>
    </>
  );
}

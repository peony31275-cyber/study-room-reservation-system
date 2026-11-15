import type { ReactNode } from 'react';
import { Link } from 'react-router';
import type { Reservation } from '../../api/types';
import { Icon } from '../../components/ui/Icon';
import { formatShortDate, formatTimeRange } from '../../time/format';
import { floorLabel } from '../rooms/labels';
import styles from './ReservationSummary.module.css';
import { reservationTimes } from './status';
import { StatusBadge } from './StatusBadge';

interface ReservationSummaryProps {
  readonly reservation: Reservation;
  /** Extra actions next to the details link, such as a quick check-in. */
  readonly actions?: ReactNode;
}

/** One reservation in a list: when, where, which seat, its status, and a link to its page. */
export function ReservationSummary({ reservation, actions }: ReservationSummaryProps) {
  const { start, end } = reservationTimes(reservation);
  return (
    <article className={styles.item} aria-label={`Reservation ${String(reservation.id)}`}>
      <div className={styles.when}>
        <span className={styles.date}>{formatShortDate(start.toPlainDate())}</span>
        <span className={styles.time}>{formatTimeRange(start, end)}</span>
      </div>
      <div className={styles.where}>
        <p className={styles.room}>
          {reservation.room.name} <span className={styles.code}>{reservation.room.code}</span>
        </p>
        <p className={styles.meta}>
          <Icon name="seat" size={15} /> Seat {reservation.seat.label}
          <span aria-hidden="true"> · </span>
          {floorLabel(reservation.room.floor)}
        </p>
      </div>
      <div className={styles.status}>
        <StatusBadge status={reservation.status} />
      </div>
      <div className={styles.actions}>
        {actions}
        <Link to={`/reservations/${String(reservation.id)}`} className={styles.details}>
          Details <span className="visually-hidden">of the reservation of seat {reservation.seat.label}</span>
        </Link>
      </div>
    </article>
  );
}

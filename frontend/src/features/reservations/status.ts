import type { Temporal } from 'temporal-polyfill';
import type { Reservation, ReservationStatus } from '../../api/types';
import type { BadgeTone } from '../../components/ui/layout';
import { fromApiInstant } from '../../time/libraryTime';

interface StatusMeta {
  readonly label: string;
  readonly tone: BadgeTone;
  readonly description: string;
}

export const STATUS_META: Readonly<Record<ReservationStatus, StatusMeta>> = {
  CONFIRMED: {
    label: 'Confirmed',
    tone: 'blue',
    description: 'Your seat is reserved. Check in when you arrive, within the check-in window.',
  },
  CHECKED_IN: {
    label: 'Checked in',
    tone: 'teal',
    description: 'You’ve checked in. The seat is yours until the reservation ends.',
  },
  COMPLETED: {
    label: 'Completed',
    tone: 'green',
    description: 'You checked in, and the reservation has ended.',
  },
  CANCELLED: {
    label: 'Cancelled',
    tone: 'neutral',
    description: 'This reservation was cancelled, and its time was released for others.',
  },
  NO_SHOW: {
    label: 'No-show',
    tone: 'amber',
    description: 'Nobody checked in before the check-in window closed, so the seat was released.',
  },
};

/** A reservation's times in the library's time zone. */
export interface ReservationTimes {
  readonly start: Temporal.ZonedDateTime;
  readonly end: Temporal.ZonedDateTime;
}

export function reservationTimes(reservation: Reservation): ReservationTimes {
  return { start: fromApiInstant(reservation.startTime), end: fromApiInstant(reservation.endTime) };
}

/** The shape the cancellation and check-in rules work on. */
export function timed(reservation: Reservation) {
  const { start, end } = reservationTimes(reservation);
  return { status: reservation.status, start: start.toInstant(), end: end.toInstant() };
}

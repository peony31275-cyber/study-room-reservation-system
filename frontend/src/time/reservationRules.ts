import { Temporal } from 'temporal-polyfill';
import type { ReservationStatus } from '../api/types';
import { bookingRules, type BookingRules } from '../config';

/**
 * When the owner can cancel or check in, mirrored from the backend's rules so the app can offer or explain
 * the action. The server checks again and decides; a 409 from it wins over anything computed here.
 */

interface Timed {
  readonly status: ReservationStatus;
  readonly start: Temporal.Instant;
  readonly end: Temporal.Instant;
}

/** The last moment a cancellation can be asked for, exclusive. */
export function cancellationDeadline(
  start: Temporal.Instant,
  rules: BookingRules = bookingRules,
): Temporal.Instant {
  return start.subtract({ minutes: rules.cancellationCutoffMinutes });
}

export function canCancel(
  reservation: Timed,
  at: Temporal.Instant,
  rules: BookingRules = bookingRules,
): boolean {
  return (
    reservation.status === 'CONFIRMED' &&
    Temporal.Instant.compare(at, cancellationDeadline(reservation.start, rules)) < 0
  );
}

export interface CheckInWindow {
  readonly opensAt: Temporal.Instant;
  readonly closesAt: Temporal.Instant;
}

export function checkInWindow(start: Temporal.Instant, rules: BookingRules = bookingRules): CheckInWindow {
  return {
    opensAt: start.subtract({ minutes: rules.checkInOpensBeforeMinutes }),
    closesAt: start.add({ minutes: rules.checkInClosesAfterMinutes }),
  };
}

/** Whether check-in applies at all (only to a confirmed reservation), and if so whether it's open now. */
export type CheckInState = 'not-applicable' | 'not-yet' | 'open' | 'closed';

export function checkInState(
  reservation: Timed,
  at: Temporal.Instant,
  rules: BookingRules = bookingRules,
): CheckInState {
  if (reservation.status !== 'CONFIRMED') {
    return 'not-applicable';
  }
  const window = checkInWindow(reservation.start, rules);
  if (Temporal.Instant.compare(at, window.opensAt) < 0) {
    return 'not-yet';
  }
  // Both ends of the window are included; never once the reservation has ended.
  if (
    Temporal.Instant.compare(at, window.closesAt) > 0 ||
    Temporal.Instant.compare(at, reservation.end) >= 0
  ) {
    return 'closed';
  }
  return 'open';
}

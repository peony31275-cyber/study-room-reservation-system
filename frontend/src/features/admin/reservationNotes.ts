import { Temporal } from 'temporal-polyfill';
import type { AdminReservation } from '../../api/admin';

/**
 * Whether an administrator can cancel a reservation (DELETE /api/v1/admin/reservations/{id}): CONFIRMED and
 * not ended, even past its owner's cutoff or once started. The server decides; this only offers the action.
 */
export function canCancelAsAdmin(reservation: AdminReservation, at: Temporal.Instant): boolean {
  return (
    reservation.status === 'CONFIRMED' &&
    Temporal.Instant.compare(at, Temporal.Instant.from(reservation.endTime)) < 0
  );
}

/** Why a reservation can't be cancelled through the administrators' cancellation, or null if it can. */
export function whyNotCancellable(reservation: AdminReservation, at: Temporal.Instant): string | null {
  switch (reservation.status) {
    case 'CONFIRMED':
      return canCancelAsAdmin(reservation, at)
        ? null
        : 'It has ended: only a reservation that hasn’t ended can be cancelled.';
    case 'CHECKED_IN':
      return 'The student has checked in and is using the seat. A checked-in reservation can’t be cancelled; it completes by itself when it ends.';
    case 'COMPLETED':
      return 'It’s over: the student checked in, and it ended. Completed reservations stay as history.';
    case 'CANCELLED':
      return 'It’s already cancelled, and its time was released then.';
    case 'NO_SHOW':
      return 'Nobody checked in before the check-in window closed, so it was recorded as a no-show and its seat released. There’s nothing left to cancel.';
  }
}

/** Who cancelled it, from the account id the API returns: its owner, or an administrator. */
export function cancelledByText(reservation: AdminReservation): string | null {
  if (reservation.cancelledByUserId === null) {
    return null;
  }
  return reservation.cancelledByUserId === reservation.owner.id
    ? 'by the student'
    : `by an administrator (account #${String(reservation.cancelledByUserId)})`;
}

/** A cancellation reason's limit (AdminReservationController: one line, at most 255 characters). */
export const REASON_MAX_LENGTH = 255;

/** What's wrong with a cancellation reason, or undefined. */
export function reasonProblem(reason: string): string | undefined {
  const trimmed = reason.trim();
  if (trimmed.length > REASON_MAX_LENGTH) {
    return `Use at most ${String(REASON_MAX_LENGTH)} characters (now ${String(trimmed.length)}).`;
  }
  if (/\p{Cc}/u.test(trimmed)) {
    return 'Use one line, without tabs or other control characters.';
  }
  return undefined;
}

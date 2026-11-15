import { useRef, useState } from 'react';
import type { Temporal } from 'temporal-polyfill';
import { describeError } from '../../api/errorMessages';
import { useCancelReservation, useCheckIn } from '../../api/queries';
import type { Reservation, ReservationStatus } from '../../api/types';
import { Button } from '../../components/ui/Button';
import { ConfirmDialog } from '../../components/ui/ConfirmDialog';
import { Alert, type AlertTone } from '../../components/ui/feedback';
import { Icon } from '../../components/ui/Icon';
import { bookingRules } from '../../config';
import { formatInterval, formatTime } from '../../time/format';
import { describeMinutes } from '../../time/libraryTime';
import { canCancel, cancellationDeadline, checkInState, checkInWindow } from '../../time/reservationRules';
import styles from './ReservationActions.module.css';
import { reservationTimes, timed } from './status';

interface Feedback {
  readonly tone: AlertTone;
  readonly title: string;
  readonly message: string;
}

/** What's left to do once a reservation is no longer confirmed: nothing a student can change. */
const SETTLED: Readonly<Record<Exclude<ReservationStatus, 'CONFIRMED'>, string>> = {
  CHECKED_IN: 'You’re checked in: there’s nothing more to do. The reservation ends on its own.',
  COMPLETED: 'This reservation is over. Nothing more can be changed.',
  CANCELLED: 'This reservation is cancelled. Nothing more can be changed.',
  NO_SHOW: 'This reservation was missed. Nothing more can be changed.',
};

interface ReservationActionsProps {
  readonly reservation: Reservation;
  readonly now: Temporal.Instant;
  /** Only the check-in button, when it's open: for lists. */
  readonly compact?: boolean;
}

/**
 * Check-in and cancellation, offered when the rules (mirrored from the backend) say they could succeed,
 * and explained when they can't yet or no longer. The server decides: its 409 is shown as it comes, and
 * the reservation is reloaded so the page shows its current state.
 */
export function ReservationActions({ reservation, now, compact = false }: ReservationActionsProps) {
  const cancel = useCancelReservation();
  const checkIn = useCheckIn();
  const [confirmingCancel, setConfirmingCancel] = useState(false);
  const [feedback, setFeedback] = useState<Feedback | null>(null);
  // Set at the first click, before React re-renders the disabled buttons: a double click acts once.
  const submitting = useRef(false);
  const release = () => {
    submitting.current = false;
  };

  const rules = timed(reservation);
  const checkInStatus = checkInState(rules, now);
  const cancellable = canCancel(rules, now);
  const { start, end } = reservationTimes(reservation);
  const checkInTimes = checkInWindow(rules.start);
  const toLocal = (instant: Temporal.Instant) =>
    formatTime(instant.toZonedDateTimeISO(bookingRules.timeZone));
  const busy = cancel.isPending || checkIn.isPending;

  const doCheckIn = () => {
    if (submitting.current) {
      return;
    }
    submitting.current = true;
    setFeedback(null);
    checkIn.mutate(reservation.id, {
      onSettled: release,
      onSuccess: () => {
        setFeedback({
          tone: 'success',
          title: 'Checked in',
          message: `Seat ${reservation.seat.label} is yours until ${formatTime(end)}.`,
        });
      },
      onError: (error) => {
        setFeedback({ tone: 'danger', ...describeError(error) });
      },
    });
  };

  const doCancel = () => {
    if (submitting.current) {
      return;
    }
    submitting.current = true;
    setFeedback(null);
    cancel.mutate(reservation.id, {
      onSettled: release,
      onSuccess: () => {
        setConfirmingCancel(false);
        setFeedback({
          tone: 'success',
          title: 'Reservation cancelled',
          message: 'Its time is free again for others.',
        });
      },
      onError: (error) => {
        setConfirmingCancel(false);
        setFeedback({ tone: 'danger', ...describeError(error) });
      },
    });
  };

  const feedbackAlert =
    feedback === null ? null : (
      <Alert tone={feedback.tone} title={feedback.title}>
        {feedback.message}
      </Alert>
    );

  if (compact) {
    return checkInStatus === 'open' || feedback !== null ? (
      <div className={styles.compact}>
        {checkInStatus === 'open' && (
          <Button variant="accent" size="sm" onClick={doCheckIn} loading={checkIn.isPending}>
            Check in <span className="visually-hidden">to seat {reservation.seat.label}</span>
          </Button>
        )}
        {feedbackAlert}
      </div>
    ) : null;
  }

  const cutoff = describeMinutes(bookingRules.cancellationCutoffMinutes);
  // Rendered for every status, so the outcome of an action (or the server's refusal) stays on screen
  // after the reservation it changed has been reloaded.
  return (
    <div className={styles.actions}>
      {feedbackAlert}
      {reservation.status !== 'CONFIRMED' && <p className={styles.settled}>{SETTLED[reservation.status]}</p>}
      {reservation.status === 'CONFIRMED' && (
        <>
          <section className={styles.action} aria-labelledby={`check-in-${String(reservation.id)}`}>
            <div className={styles.actionText}>
              <h3 id={`check-in-${String(reservation.id)}`}>Check in</h3>
              {checkInStatus === 'open' && (
                <p>
                  Check-in is open until {toLocal(checkInTimes.closesAt)}. Check in once you’re at your seat.
                </p>
              )}
              {checkInStatus === 'not-yet' && (
                <p>
                  Check-in opens at {toLocal(checkInTimes.opensAt)},{' '}
                  {describeMinutes(bookingRules.checkInOpensBeforeMinutes)} before the start.
                </p>
              )}
              {checkInStatus === 'closed' && <p>Check-in closed at {toLocal(checkInTimes.closesAt)}.</p>}
            </div>
            {checkInStatus === 'open' && (
              <Button
                variant="accent"
                onClick={doCheckIn}
                loading={checkIn.isPending}
                disabled={cancel.isPending}
                icon={<Icon name="check" size={18} />}
              >
                Check in now
              </Button>
            )}
          </section>
          <section className={styles.action} aria-labelledby={`cancel-${String(reservation.id)}`}>
            <div className={styles.actionText}>
              <h3 id={`cancel-${String(reservation.id)}`}>Cancel</h3>
              {cancellable ? (
                <p>
                  You can cancel until {toLocal(cancellationDeadline(rules.start))}, {cutoff} before the
                  start. The time is released for others at once.
                </p>
              ) : (
                <p>
                  Cancellation closed at {toLocal(cancellationDeadline(rules.start))}, {cutoff} before the
                  start.
                </p>
              )}
            </div>
            {cancellable && (
              <Button
                variant="secondary"
                onClick={() => {
                  setFeedback(null);
                  setConfirmingCancel(true);
                }}
                disabled={busy}
              >
                Cancel reservation
              </Button>
            )}
          </section>
        </>
      )}
      <ConfirmDialog
        open={confirmingCancel}
        title="Cancel this reservation?"
        confirmLabel="Yes, cancel it"
        cancelLabel="Keep it"
        tone="danger"
        pending={cancel.isPending}
        onConfirm={doCancel}
        onCancel={() => {
          setConfirmingCancel(false);
        }}
      >
        <p>
          Seat {reservation.seat.label} in {reservation.room.name}, {formatInterval(start, end)}. It stays in
          your history as cancelled, and the seat becomes free for others.
        </p>
      </ConfirmDialog>
    </div>
  );
}

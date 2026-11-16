import type { ErrorDescription } from '../../api/errorMessages';
import type { Reservation, RoomDetails, Seat } from '../../api/types';
import { Button, ButtonLink } from '../../components/ui/Button';
import { ConfirmDialog } from '../../components/ui/ConfirmDialog';
import { Alert } from '../../components/ui/feedback';
import { bookingRules } from '../../config';
import { formatInterval } from '../../time/format';
import { describeMinutes, type BookingInterval } from '../../time/libraryTime';
import styles from './booking.module.css';

interface BookingPanelProps {
  readonly room: RoomDetails;
  readonly seat: Seat | null;
  readonly interval: BookingInterval | null;
  /** The booking under review, shown in the confirmation exactly as it will be booked; null: no confirmation. */
  readonly reviewing: { readonly seat: Seat; readonly interval: BookingInterval } | null;
  readonly pending: boolean;
  readonly error: ErrorDescription | null;
  readonly booked: Reservation | null;
  readonly onReview: () => void;
  readonly onConfirm: () => void;
  readonly onCancelReview: () => void;
  readonly onBookAnother: () => void;
}

function Summary({ room, seat, interval }: { room: RoomDetails; seat: Seat; interval: BookingInterval }) {
  const minutes = interval.start.until(interval.end, { largestUnit: 'minutes' }).minutes;
  return (
    <dl className={styles.summary}>
      <dt>Room</dt>
      <dd>
        {room.name} ({room.code})
      </dd>
      <dt>Seat</dt>
      <dd>{seat.label}</dd>
      <dt>When</dt>
      <dd>{formatInterval(interval.start, interval.end)}</dd>
      <dt>Length</dt>
      <dd>{describeMinutes(minutes)}</dd>
    </dl>
  );
}

/**
 * The chosen seat and time, the booking's confirmation, and its result. Booking takes an explicit
 * confirmation, and the confirm button is disabled while the request is under way, so nothing is booked
 * twice. The confirmation shows the booking under review, never the page's later choice. Only the server's
 * answer says whether the seat is booked.
 */
export function BookingPanel(props: BookingPanelProps) {
  const { room, seat, interval, reviewing, booked, error } = props;

  if (booked !== null) {
    return (
      <div className={styles.panel}>
        <Alert tone="success" title="Seat booked">
          Seat {booked.seat.label} in {booked.room.name} is reserved for you. Check in when you arrive, from{' '}
          {describeMinutes(bookingRules.checkInOpensBeforeMinutes)} before the start.
        </Alert>
        <div className={styles.successActions}>
          <ButtonLink to={`/reservations/${String(booked.id)}`} variant="primary">
            View reservation
          </ButtonLink>
          <Button variant="secondary" onClick={props.onBookAnother}>
            Book another seat
          </Button>
        </div>
      </div>
    );
  }

  return (
    <div className={styles.panel}>
      {error !== null && (
        <Alert tone="danger" title={error.title}>
          {error.message}
        </Alert>
      )}
      {seat === null || interval === null ? (
        <p className={styles.note}>Choose a time and a free seat, then review your booking here.</p>
      ) : (
        <>
          <Summary room={room} seat={seat} interval={interval} />
          <p className={styles.note}>
            The seat map is a snapshot: the seat is yours only once the booking is confirmed.
          </p>
          <Button variant="primary" size="lg" fullWidth onClick={props.onReview} disabled={props.pending}>
            Book seat {seat.label}
          </Button>
        </>
      )}
      <ConfirmDialog
        open={reviewing !== null}
        title="Confirm your booking"
        confirmLabel="Confirm booking"
        cancelLabel="Go back"
        pending={props.pending}
        onConfirm={props.onConfirm}
        onCancel={props.onCancelReview}
      >
        {reviewing !== null && <Summary room={room} seat={reviewing.seat} interval={reviewing.interval} />}
      </ConfirmDialog>
    </div>
  );
}

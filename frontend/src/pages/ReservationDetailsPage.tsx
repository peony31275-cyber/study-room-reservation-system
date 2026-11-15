import { Link, useParams } from 'react-router';
import { isApiError } from '../api/ApiError';
import { useReservationQuery } from '../api/queries';
import type { Reservation } from '../api/types';
import { EmptyState, ErrorState, LoadingState } from '../components/ui/feedback';
import { Icon } from '../components/ui/Icon';
import { Card, CardHeader, PageHeader } from '../components/ui/layout';
import { ReservationActions } from '../features/reservations/ReservationActions';
import { reservationTimes, STATUS_META } from '../features/reservations/status';
import { StatusBadge } from '../features/reservations/StatusBadge';
import { floorLabel } from '../features/rooms/labels';
import { useDocumentTitle } from '../hooks/useDocumentTitle';
import { useNow } from '../hooks/useNow';
import { formatDateTime, formatLongDate, formatTimeRange } from '../time/format';
import { describeMinutes, fromApiInstant } from '../time/libraryTime';
import styles from './Page.module.css';

function BackToReservations() {
  return (
    <Link to="/reservations" className={styles.backLink}>
      <Icon name="chevronLeft" size={16} /> My reservations
    </Link>
  );
}

/** One of the student's reservations (GET /api/v1/reservations/{id}), with check-in and cancellation. */
export function ReservationDetailsPage() {
  const { reservationId } = useParams();
  const id = reservationId !== undefined && /^\d+$/.test(reservationId) ? Number(reservationId) : Number.NaN;
  if (!Number.isSafeInteger(id) || id <= 0) {
    return <ReservationNotFound />;
  }
  return <ReservationLoader key={id} id={id} />;
}

function ReservationNotFound() {
  useDocumentTitle('Reservation not found');
  return (
    <>
      <PageHeader eyebrow={<BackToReservations />} title="Reservation not found" />
      <EmptyState icon="calendar" title="This reservation doesn’t exist, or isn’t yours">
        Your own reservations, of every status, are listed under My reservations.
      </EmptyState>
    </>
  );
}

function ReservationLoader({ id }: { readonly id: number }) {
  const reservation = useReservationQuery(id);
  useDocumentTitle(reservation.data === undefined ? 'Reservation' : `Seat ${reservation.data.seat.label}`);
  if (reservation.isError && isApiError(reservation.error) && reservation.error.status === 404) {
    return <ReservationNotFound />;
  }
  if (reservation.isError) {
    return (
      <>
        <PageHeader eyebrow={<BackToReservations />} title="Reservation" />
        <ErrorState
          error={reservation.error}
          onRetry={() => void reservation.refetch()}
          retrying={reservation.isFetching}
        />
      </>
    );
  }
  if (reservation.isPending) {
    return <LoadingState label="Loading the reservation…" />;
  }
  return <ReservationView reservation={reservation.data} />;
}

function ReservationView({ reservation }: { readonly reservation: Reservation }) {
  const now = useNow(15_000);
  const { start, end } = reservationTimes(reservation);
  const minutes = start.until(end, { largestUnit: 'minutes' }).minutes;
  const meta = STATUS_META[reservation.status];
  return (
    <>
      <PageHeader
        eyebrow={<BackToReservations />}
        title={`Seat ${reservation.seat.label} · ${reservation.room.name}`}
        description={
          <span className={styles.roomFacts}>
            <StatusBadge status={reservation.status} />
            <span>{meta.description}</span>
          </span>
        }
      />
      <div className={styles.withSidebar}>
        <Card as="section" aria-labelledby="details-heading">
          <CardHeader titleId="details-heading" title="Details" />
          <dl className={styles.details}>
            <dt>Date</dt>
            <dd>{formatLongDate(start.toPlainDate())}</dd>
            <dt>Time</dt>
            <dd>{formatTimeRange(start, end)}</dd>
            <dt>Length</dt>
            <dd>{describeMinutes(minutes)}</dd>
            <dt>Room</dt>
            <dd>
              <Link to={`/rooms/${String(reservation.room.id)}`}>
                {reservation.room.name} ({reservation.room.code})
              </Link>
            </dd>
            <dt>Floor</dt>
            <dd>{floorLabel(reservation.room.floor)}</dd>
            <dt>Seat</dt>
            <dd>{reservation.seat.label}</dd>
            <dt>Booked</dt>
            <dd>{formatDateTime(fromApiInstant(reservation.createdAt))}</dd>
            {reservation.checkedInAt !== null && (
              <>
                <dt>Checked in</dt>
                <dd>{formatDateTime(fromApiInstant(reservation.checkedInAt))}</dd>
              </>
            )}
            {reservation.cancelledAt !== null && (
              <>
                <dt>Cancelled</dt>
                <dd>
                  {formatDateTime(fromApiInstant(reservation.cancelledAt))}
                  {reservation.cancelledBy === 'ADMINISTRATOR' ? ', by the library' : ', by you'}
                </dd>
              </>
            )}
            {reservation.cancellationReason !== null && (
              <>
                <dt>Reason</dt>
                <dd>{reservation.cancellationReason}</dd>
              </>
            )}
            <dt>Reference</dt>
            <dd>#{reservation.id}</dd>
          </dl>
        </Card>
        <Card as="section" aria-labelledby="actions-heading">
          <CardHeader titleId="actions-heading" title="What you can do" />
          <ReservationActions reservation={reservation} now={now} />
        </Card>
      </div>
    </>
  );
}

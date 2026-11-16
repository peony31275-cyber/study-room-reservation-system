import { useQueryClient } from '@tanstack/react-query';
import { useRef, useState } from 'react';
import { Link, useParams, useSearchParams } from 'react-router';
import { isApiError } from '../api/ApiError';
import { describeError, type ErrorDescription } from '../api/errorMessages';
import {
  queryKeys,
  useAvailabilityQuery,
  useCreateReservation,
  useRoomQuery,
  useRoomSeatsQuery,
} from '../api/queries';
import type { Reservation, RoomDetails, Seat } from '../api/types';
import { Alert, EmptyState, ErrorState, LoadingState } from '../components/ui/feedback';
import { Icon } from '../components/ui/Icon';
import { Badge, Card, CardHeader, PageHeader } from '../components/ui/layout';
import { BookingPanel } from '../features/booking/BookingPanel';
import { chooseInterval } from '../features/booking/intervalChoice';
import { IntervalPicker } from '../features/booking/IntervalPicker';
import { SeatGrid } from '../features/booking/SeatGrid';
import { AMENITY_LABELS, floorLabel, ROOM_TYPE_LABELS, seatCountLabel } from '../features/rooms/labels';
import { useDocumentTitle } from '../hooks/useDocumentTitle';
import { useNow } from '../hooks/useNow';
import { formatPlainTime, zoneAbbreviation } from '../time/format';
import { parseLocalTime, toApiTimestamp, type BookingInterval } from '../time/libraryTime';
import styles from './Page.module.css';

function BackToRooms() {
  return (
    <Link to="/rooms" className={styles.backLink}>
      <Icon name="chevronLeft" size={16} /> All rooms
    </Link>
  );
}

/** One room: its details and seats, a time to choose, the free seats then, and the booking. */
export function RoomDetailsPage() {
  const { roomId } = useParams();
  const id = roomId !== undefined && /^\d+$/.test(roomId) ? Number(roomId) : Number.NaN;
  if (!Number.isSafeInteger(id) || id <= 0) {
    return <RoomNotFound />;
  }
  return <RoomLoader key={id} id={id} />;
}

function RoomNotFound() {
  useDocumentTitle('Room not found');
  return (
    <>
      <PageHeader eyebrow={<BackToRooms />} title="Room not found" />
      <EmptyState icon="door" title="This room doesn’t exist or isn’t open for booking">
        It may have been closed by the library. Browse the rooms that are open.
      </EmptyState>
    </>
  );
}

function RoomLoader({ id }: { readonly id: number }) {
  const room = useRoomQuery(id);
  const seats = useRoomSeatsQuery(id);
  useDocumentTitle(room.data?.name ?? 'Room');

  if (room.isError && isApiError(room.error) && room.error.status === 404) {
    return <RoomNotFound />;
  }
  if (room.isError || seats.isError) {
    return (
      <>
        <PageHeader eyebrow={<BackToRooms />} title="Room" />
        <ErrorState
          error={room.error ?? seats.error}
          onRetry={() => {
            void room.refetch();
            void seats.refetch();
          }}
        />
      </>
    );
  }
  if (room.isPending || seats.isPending) {
    return <LoadingState label="Loading room…" />;
  }
  return <RoomView room={room.data} seats={seats.data} />;
}

/** The booking under review in the confirmation: exactly what it shows, and exactly what confirming books. */
interface Review {
  readonly seat: Seat;
  readonly interval: BookingInterval;
  /** The interval as the API gets it. */
  readonly start: string;
  readonly end: string;
}

const CHOICE_CHANGED: ErrorDescription = {
  title: 'Your choice changed',
  message:
    'The start time you were reviewing has passed, or the seat is no longer free, so nothing was booked. Check the time and the seat, then review the booking again.',
};

function RoomView({ room, seats }: { readonly room: RoomDetails; readonly seats: readonly Seat[] }) {
  const now = useNow(30_000);
  const [params, setParams] = useSearchParams();
  const queryClient = useQueryClient();
  const book = useCreateReservation();
  const [selectedSeatId, setSelectedSeatId] = useState<number | null>(null);
  const [review, setReview] = useState<Review | null>(null);
  const [bookingError, setBookingError] = useState<ErrorDescription | null>(null);
  const [booked, setBooked] = useState<Reservation | null>(null);
  // Set at the first click, before React re-renders the disabled button: a double click books once.
  const submitting = useRef(false);

  const hours = {
    opensAt: parseLocalTime(room.openingHours.opensAt),
    closesAt: parseLocalTime(room.openingHours.closesAt),
  };
  const choice = chooseInterval(
    { date: params.get('date'), start: params.get('start'), duration: params.get('duration') },
    hours,
    now,
  );
  const apiInterval =
    choice.interval !== null && choice.problem === null
      ? { start: toApiTimestamp(choice.interval.start), end: toApiTimestamp(choice.interval.end) }
      : null;
  const availability = useAvailabilityQuery(room.id, apiInterval);
  const freeIds =
    availability.data === undefined ? null : new Set(availability.data.availableSeats.map((seat) => seat.id));
  // A choice counts only while the latest answer lists the seat as free.
  const selectedSeat =
    seats.find((seat) => seat.id === selectedSeatId && freeIds?.has(seat.id) === true) ?? null;

  // A review stands only while the page still offers exactly what it shows: that seat, free, for that
  // interval. Time passing moves the start once the chosen one has begun (chooseInterval), and fresh
  // availability can take the seat; then the confirmation closes and says why, instead of reopening on a
  // booking the student never reviewed. A request already sent is left to the server's answer.
  if (
    review !== null &&
    !book.isPending &&
    !(
      selectedSeat?.id === review.seat.id &&
      apiInterval !== null &&
      apiInterval.start === review.start &&
      apiInterval.end === review.end
    )
  ) {
    setReview(null);
    setBookingError(CHOICE_CHANGED);
  }

  const choose = (change: { date?: string; start?: string; duration?: number }) => {
    const next = new URLSearchParams(params);
    if (change.date !== undefined) {
      next.set('date', change.date);
      next.delete('start');
    }
    if (change.start !== undefined) {
      next.set('start', change.start);
    }
    if (change.duration !== undefined) {
      next.set('duration', String(change.duration));
    }
    setParams(next, { replace: true });
    setBookingError(null);
  };

  const confirm = () => {
    if (submitting.current || review === null) {
      return;
    }
    submitting.current = true;
    book.mutate(
      { seatId: review.seat.id, startTime: review.start, endTime: review.end },
      {
        onSuccess: (reservation) => {
          setReview(null);
          setBookingError(null);
          setSelectedSeatId(null);
          setBooked(reservation);
        },
        onError: (error) => {
          setReview(null);
          setBookingError(describeError(error));
          if (isApiError(error) && error.code === 'SEAT_ALREADY_RESERVED') {
            setSelectedSeatId(null);
            void queryClient.invalidateQueries({ queryKey: queryKeys.rooms.availabilityOf(room.id) });
          }
        },
        onSettled: () => {
          submitting.current = false;
        },
      },
    );
  };

  const opens = formatPlainTime(hours.opensAt);
  const closes = formatPlainTime(hours.closesAt);
  const zone = choice.interval === null ? '' : ` (${zoneAbbreviation(choice.interval.start)})`;
  const freeCount = availability.data?.availableSeats.length;

  return (
    <>
      <PageHeader
        eyebrow={<BackToRooms />}
        title={room.name}
        description={
          <span className={styles.roomFacts}>
            <span>
              <Badge tone="navy">{ROOM_TYPE_LABELS[room.roomType]}</Badge>
            </span>
            <span>
              <Icon name="door" size={16} /> {room.code}
            </span>
            <span>
              <Icon name="floor" size={16} /> {floorLabel(room.floor)}
            </span>
            <span>
              <Icon name="seat" size={16} /> {seatCountLabel(room.activeSeats)}
            </span>
            <span>
              <Icon name="clock" size={16} /> Open {opens} – {closes}
            </span>
          </span>
        }
      />
      <div className={styles.stack}>
        {(room.description !== null || room.amenities.length > 0) && (
          <Card as="section" aria-labelledby="about-heading">
            <CardHeader titleId="about-heading" title="About this room" />
            {room.description !== null && <p>{room.description}</p>}
            {room.amenities.length > 0 && (
              <ul className={styles.chips} aria-label="Amenities" style={{ marginTop: 'var(--space-3)' }}>
                {room.amenities.map((amenity) => (
                  <li key={amenity}>{AMENITY_LABELS[amenity]}</li>
                ))}
              </ul>
            )}
          </Card>
        )}
        <div className={styles.withSidebar}>
          <Card as="section" aria-labelledby="seats-heading">
            <IntervalPicker
              dateOptions={choice.dateOptions}
              startOptions={choice.startOptions}
              durationOptions={choice.durationOptions}
              date={choice.date}
              start={choice.start}
              duration={choice.duration}
              onDateChange={(date) => {
                choose({ date });
              }}
              onStartChange={(start) => {
                choose({ start });
              }}
              onDurationChange={(duration) => {
                choose({ duration });
              }}
              zoneNote={`All times are library time${zone}, the room’s own time zone.`}
            />
            <div style={{ marginTop: 'var(--space-6)' }}>
              <CardHeader
                titleId="seats-heading"
                title="Seats"
                description={
                  freeCount === undefined
                    ? undefined
                    : `${String(freeCount)} of ${String(availability.data?.activeSeats ?? seats.length)} free for this time`
                }
              />
              {choice.problem !== null && <Alert tone="warning">{choice.problem.message}</Alert>}
              {choice.interval === null && (
                <Alert tone="info">No more times today. Choose another date to see the free seats.</Alert>
              )}
              {availability.isError && (
                <ErrorState
                  error={availability.error}
                  onRetry={() => void availability.refetch()}
                  retrying={availability.isFetching}
                />
              )}
              {apiInterval !== null && availability.isPending && (
                <LoadingState label="Checking which seats are free…" />
              )}
              {seats.length === 0 ? (
                <EmptyState icon="seat" title="No seats in service">
                  This room has no seats that can be booked right now.
                </EmptyState>
              ) : (
                <SeatGrid
                  seats={seats}
                  available={freeIds}
                  selectedId={selectedSeat?.id ?? null}
                  onSelect={(seat) => {
                    setSelectedSeatId(seat.id);
                    setBookingError(null);
                    setBooked(null);
                  }}
                />
              )}
            </div>
          </Card>
          <Card
            as="section"
            aria-labelledby="booking-heading"
            style={{ position: 'sticky', top: 'calc(var(--header-height) + 1rem)' }}
          >
            <CardHeader titleId="booking-heading" title="Your booking" />
            <BookingPanel
              room={room}
              seat={selectedSeat}
              interval={choice.problem === null ? choice.interval : null}
              reviewing={review}
              pending={book.isPending}
              error={bookingError}
              booked={booked}
              onReview={() => {
                if (selectedSeat === null || apiInterval === null || choice.interval === null) {
                  return;
                }
                setBookingError(null);
                setReview({ seat: selectedSeat, interval: choice.interval, ...apiInterval });
              }}
              onConfirm={confirm}
              onCancelReview={() => {
                setReview(null);
              }}
              onBookAnother={() => {
                setBooked(null);
              }}
            />
          </Card>
        </div>
      </div>
    </>
  );
}

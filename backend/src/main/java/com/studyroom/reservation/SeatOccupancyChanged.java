package com.studyroom.reservation;

import java.util.Objects;
import java.util.Set;

/**
 * Announces that the seats taken in these rooms changed: a reservation was booked, cancelled, or
 * recorded as a no-show or completed, so an interval of one of their seats is taken now, or free
 * again. A check-in announces nothing: a checked-in reservation takes its seat exactly as the
 * confirmed one did.
 *
 * <p>Published inside the change's transaction, after its write: by the booking, both
 * cancellations, and the lifecycle job once per batch, with every room the batch touched. A listener
 * that must act only once the change is committed listens with {@code @TransactionalEventListener},
 * as the availability cache does; a transaction that rolls back announces nothing. The reservation
 * module doesn't know who listens, or whether anyone does.
 *
 * @param roomIds the rooms concerned, never empty
 * @param cause   what happened
 */
public record SeatOccupancyChanged(Set<Long> roomIds, Cause cause) {

    public SeatOccupancyChanged {
        roomIds = Set.copyOf(roomIds);
        Objects.requireNonNull(cause, "cause");
        if (roomIds.isEmpty()) {
            throw new IllegalArgumentException("A change of occupancy concerns at least one room");
        }
    }

    static SeatOccupancyChanged inRoom(long roomId, Cause cause) {
        return new SeatOccupancyChanged(Set.of(roomId), cause);
    }

    /** What happened. */
    public enum Cause {

        /** A new confirmed reservation: its interval is taken. */
        BOOKING,

        /** A confirmed reservation was cancelled, by its owner or an administrator: its interval is free. */
        CANCELLATION,

        /** A confirmed reservation became a no-show: the rest of its interval is free. */
        NO_SHOW,

        /**
         * A checked-in reservation completed at its end. What's free from now on doesn't change (it had
         * ended), but it's announced like the others.
         */
        COMPLETION
    }
}

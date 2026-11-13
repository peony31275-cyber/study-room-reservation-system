package com.studyroom.room;

import java.time.Instant;
import java.time.LocalTime;

/**
 * What room administration needs to know about reservations before it takes a room or seat out of
 * service. The room module declares it, and the reservation module implements it, so the room
 * module never depends on the reservation module, which depends on it.
 *
 * <p>A reservation <em>blocks</em> deactivation while it's {@code CONFIRMED} or {@code CHECKED_IN}
 * and hasn't ended: its end is after {@code now}. Cancelled, completed and no-show reservations are
 * history and block nothing, and nor does an active one whose end has passed, which the lifecycle
 * job settles later.
 *
 * <p>The same reservations block a change of the room's opening hours that would leave them out
 * ({@link #countOutsideOpeningHours}).
 *
 * <p>Every method runs in the caller's transaction, after it has locked the room or seat row: the
 * lock first, then the question (docs/architecture.md, sections 7.8 and 7.10). The answer is then
 * final, because a booking has to lock the same row before it can insert.
 */
public interface ActiveReservations {

    /** Whether the seat has a reservation that blocks its retirement. */
    boolean existForSeat(long seatId, Instant now);

    /** Whether any seat of the room, retired ones included, has a reservation that blocks its deactivation. */
    boolean existForRoom(long roomId, Instant now);

    /**
     * How many of the room's blocking reservations, on any of its seats, retired ones included,
     * wouldn't fit the opening hours {@code opensAt} to {@code closesAt}, by the rule a booking is
     * checked with: start and end on one local date of the library's time zone, the start at or after
     * {@code opensAt}, the end at or before {@code closesAt}. A reservation under way counts whole,
     * its past part included: one that began at 08:00 keeps an opening time of 08:30 from taking
     * effect until it has ended.
     */
    long countOutsideOpeningHours(long roomId, LocalTime opensAt, LocalTime closesAt, Instant now);
}

package com.studyroom.room;

import java.time.Instant;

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
 * <p>Both methods run in the caller's transaction, after it has locked the room or seat row: the
 * lock first, then the question (docs/architecture.md, section 7.8). The answer is then final,
 * because a booking has to lock the same row before it can insert.
 */
public interface ActiveReservations {

    /** Whether the seat has a reservation that blocks its retirement. */
    boolean existForSeat(long seatId, Instant now);

    /** Whether any seat of the room, retired ones included, has a reservation that blocks its deactivation. */
    boolean existForRoom(long roomId, Instant now);
}

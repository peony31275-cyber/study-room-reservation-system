package com.studyroom.reservation;

import com.studyroom.room.ActiveReservations;
import java.time.Instant;
import java.time.LocalTime;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Answers the room module's questions before a deactivation or a change of opening hours (see
 * {@link ActiveReservations}), from the exclusion constraints' partial GiST indexes: one probe of the
 * seat's index, or one per seat of the room. It has to run inside the administrator's transaction,
 * after its row lock, so {@code MANDATORY}: called outside a transaction, it fails instead of
 * answering a question whose answer could change before it's used.
 *
 * <p>Opening hours are wall-clock times in the library's time zone, which only this module knows
 * ({@link BookingPolicy#timeZone}); PostgreSQL applies it by name, daylight-saving rules included.
 */
@Component
@Transactional(propagation = Propagation.MANDATORY)
class ActiveReservationsQuery implements ActiveReservations {

    private final ReservationRepository reservations;
    private final BookingPolicy policy;

    ActiveReservationsQuery(ReservationRepository reservations, BookingPolicy policy) {
        this.reservations = reservations;
        this.policy = policy;
    }

    @Override
    public boolean existForSeat(long seatId, Instant now) {
        return reservations.existsNotEndedOnSeat(seatId, now);
    }

    @Override
    public boolean existForRoom(long roomId, Instant now) {
        return reservations.existsNotEndedInRoom(roomId, now);
    }

    @Override
    public long countOutsideOpeningHours(long roomId, LocalTime opensAt, LocalTime closesAt, Instant now) {
        return reservations.countNotEndedInRoomOutsideHours(roomId, opensAt, closesAt, policy.timeZone().getId(), now);
    }
}

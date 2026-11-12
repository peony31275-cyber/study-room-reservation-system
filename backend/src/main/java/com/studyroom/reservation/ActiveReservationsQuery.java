package com.studyroom.reservation;

import com.studyroom.room.ActiveReservations;
import java.time.Instant;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Answers the room module's question before a deactivation (see {@link ActiveReservations}), from
 * the exclusion constraints' partial GiST indexes: one probe of the seat's index, or one per seat of
 * the room. It has to run inside the deactivation's transaction, after its row lock, so
 * {@code MANDATORY}: called outside a transaction, it fails instead of answering a question whose
 * answer could change before it's used.
 */
@Component
@Transactional(propagation = Propagation.MANDATORY)
class ActiveReservationsQuery implements ActiveReservations {

    private final ReservationRepository reservations;

    ActiveReservationsQuery(ReservationRepository reservations) {
        this.reservations = reservations;
    }

    @Override
    public boolean existForSeat(long seatId, Instant now) {
        return reservations.existsNotEndedOnSeat(seatId, now);
    }

    @Override
    public boolean existForRoom(long roomId, Instant now) {
        return reservations.existsNotEndedInRoom(roomId, now);
    }
}

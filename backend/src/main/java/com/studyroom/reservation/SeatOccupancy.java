package com.studyroom.reservation;

import java.time.Instant;
import java.util.Set;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Which seats are taken when, for availability: the reservation module's answer, without exposing
 * its repository or its entity.
 */
@Service
public class SeatOccupancy {

    private final ReservationRepository reservations;

    SeatOccupancy(ReservationRepository reservations) {
        this.reservations = reservations;
    }

    /**
     * The ids of the room's seats that have an active ({@code CONFIRMED} or {@code CHECKED_IN})
     * reservation overlapping the half-open interval [{@code start}, {@code end}). One that ends at
     * {@code start}, or starts at {@code end}, doesn't overlap. One query, served by the seat index of
     * the exclusion constraint {@code reservation_seat_no_overlap}; only ids leave the database.
     *
     * <p>Informational: by the time anyone acts on it, a seat may have been taken. A booking is
     * decided by the exclusion constraints, never by this.
     */
    @Transactional(readOnly = true)
    public Set<Long> occupiedSeatIds(long roomId, Instant start, Instant end) {
        return Set.copyOf(reservations.findOccupiedSeatIdsOfRoom(roomId, start, end));
    }
}

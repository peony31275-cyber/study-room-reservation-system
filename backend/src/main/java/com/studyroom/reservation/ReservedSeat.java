package com.studyroom.reservation;

import com.studyroom.room.BookableSeat;
import com.studyroom.room.Seat;
import io.swagger.v3.oas.annotations.media.Schema;

/** The seat of a reservation, as its responses show it. */
record ReservedSeat(long id, @Schema(example = "A12") String label) {

    static ReservedSeat of(Seat seat) {
        return new ReservedSeat(seat.getId(), seat.getLabel());
    }

    static ReservedSeat of(BookableSeat seat) {
        return new ReservedSeat(seat.seatId(), seat.seatLabel());
    }
}

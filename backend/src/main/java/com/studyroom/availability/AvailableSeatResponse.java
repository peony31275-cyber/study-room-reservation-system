package com.studyroom.availability;

import com.studyroom.room.BookableRoom;
import io.swagger.v3.oas.annotations.media.Schema;

/** A seat that's free for the whole requested interval. */
record AvailableSeatResponse(long id, @Schema(example = "A1") String label, boolean hasPowerOutlet, boolean nearWindow) {

    static AvailableSeatResponse of(BookableRoom.ActiveSeat seat) {
        return new AvailableSeatResponse(seat.id(), seat.label(), seat.hasPowerOutlet(), seat.nearWindow());
    }
}

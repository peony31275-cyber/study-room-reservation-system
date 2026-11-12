package com.studyroom.room;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * A seat of a room, built field by field from the entity. Seat browsing lists only active seats,
 * so {@code active} is always true there; it's part of the representation so that it reads the same
 * wherever seats appear. Whether a seat is free at a given time is availability, which this
 * representation doesn't cover.
 */
record SeatResponse(
        long id,
        @Schema(example = "A1") String label,
        boolean hasPowerOutlet,
        boolean nearWindow,
        @Schema(description = "Whether the seat is in service") boolean active) {

    static SeatResponse of(Seat seat) {
        return new SeatResponse(seat.getId(), seat.getLabel(), seat.hasPowerOutlet(), seat.isNearWindow(), seat.isActive());
    }
}

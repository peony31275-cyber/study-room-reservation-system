package com.studyroom.room;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * A seat as administrators see it: every seat, retired ones included, with the version an update
 * must name. Built field by field from the entity.
 */
record AdminSeatResponse(
        long id,
        @Schema(description = "The seat's room, for life") long roomId,
        @Schema(example = "A1") String label,
        boolean hasPowerOutlet,
        boolean nearWindow,
        @Schema(description = "Whether the seat is in service; false for a retired seat") boolean active,
        @Schema(description = "Optimistic-locking version: send it back with the next update", example = "0")
        long version) {

    static AdminSeatResponse of(Seat seat) {
        return new AdminSeatResponse(seat.getId(), seat.getRoomId(), seat.getLabel(), seat.hasPowerOutlet(),
                seat.isNearWindow(), seat.isActive(), seat.getVersion());
    }
}

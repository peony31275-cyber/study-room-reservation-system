package com.studyroom.availability;

import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Instant;
import java.util.List;

/**
 * The seats of a room that are free for an interval, at the moment of the request. Informational:
 * a seat listed here can be taken a moment later, and only the booking itself decides.
 *
 * @param activeSeats    the room's seats in service, free or not
 * @param availableSeats the active seats without an active reservation overlapping the interval, in
 *                       natural label order (A2 before A10)
 */
record RoomAvailabilityResponse(
        long roomId,
        String roomCode,
        String roomName,
        @Schema(description = "The start of the interval asked about (UTC)") Instant startTime,
        @Schema(description = "The end of the interval asked about, excluded (UTC)") Instant endTime,
        @Schema(description = "The room's seats in service, free or not") int activeSeats,
        @Schema(description = "The active seats free for the whole interval, in natural label order")
        List<AvailableSeatResponse> availableSeats) {

    RoomAvailabilityResponse {
        availableSeats = List.copyOf(availableSeats);
    }
}

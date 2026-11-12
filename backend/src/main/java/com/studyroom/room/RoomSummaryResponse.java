package com.studyroom.room;

import io.swagger.v3.oas.annotations.media.Schema;
import java.util.Set;

/**
 * A room in search results: what a student needs to choose one. Built field by field, so nothing
 * internal, such as the version or the timestamps, reaches a client. {@link RoomDetailsResponse}
 * has the same fields, plus the description and the total seat count.
 */
record RoomSummaryResponse(
        long id,
        String code,
        String name,
        int floor,
        RoomType roomType,
        OpeningHours openingHours,
        @Schema(description = "The room's amenities, in a fixed order") Set<Amenity> amenities,
        @Schema(description = "The number of active seats: the room's capacity. Not the seats free at a "
                + "particular time, which is availability.") long activeSeats) {

    RoomSummaryResponse {
        amenities = AmenitySets.copyOf(amenities);
    }

    static RoomSummaryResponse of(Room room, Set<Amenity> amenities, long activeSeats) {
        return new RoomSummaryResponse(room.getId(), room.getCode(), room.getName(), room.getFloor(), room.getType(),
                OpeningHours.of(room), amenities, activeSeats);
    }
}

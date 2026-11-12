package com.studyroom.room;

import io.swagger.v3.oas.annotations.media.Schema;
import java.util.Set;

/**
 * One active room in full: the fields of {@link RoomSummaryResponse}, plus the description and the
 * seat counts. Both counts come from the database when the request is made; no capacity is stored.
 */
record RoomDetailsResponse(
        long id,
        String code,
        String name,
        int floor,
        RoomType roomType,
        @Schema(description = "Free text, or null when the room has none", nullable = true) String description,
        OpeningHours openingHours,
        @Schema(description = "The room's amenities, in a fixed order") Set<Amenity> amenities,
        @Schema(description = "Every seat of the room, retired ones included") long totalSeats,
        @Schema(description = "The seats in service: the room's capacity. Not the seats free at a "
                + "particular time, which is availability.") long activeSeats) {

    RoomDetailsResponse {
        amenities = AmenitySets.copyOf(amenities);
    }

    static RoomDetailsResponse of(Room room, SeatCounts seats) {
        return new RoomDetailsResponse(room.getId(), room.getCode(), room.getName(), room.getFloor(), room.getType(),
                room.getDescription(), OpeningHours.of(room), room.getAmenities(), seats.total(), seats.active());
    }
}

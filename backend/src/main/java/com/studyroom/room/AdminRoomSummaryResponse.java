package com.studyroom.room;

import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Instant;
import java.util.Set;

/**
 * A room in the administrators' list: active or not, with both seat counts and the version an update
 * must name. Built field by field from the entity. {@link AdminRoomDetailsResponse} adds the
 * description, the creation time and the seats.
 */
record AdminRoomSummaryResponse(
        long id,
        String code,
        String name,
        int floor,
        RoomType roomType,
        OpeningHours openingHours,
        @Schema(description = "The room's amenities, in a fixed order") Set<Amenity> amenities,
        @Schema(description = "Whether students can see the room") boolean active,
        @Schema(description = "Every seat of the room, retired ones included") long totalSeats,
        @Schema(description = "The seats in service: the room's capacity") long activeSeats,
        @Schema(description = "Optimistic-locking version: send it back with the next update", example = "3")
        long version,
        @Schema(description = "When the room was last changed") Instant updatedAt) {

    AdminRoomSummaryResponse {
        amenities = AmenitySets.copyOf(amenities);
    }

    static AdminRoomSummaryResponse of(Room room, Set<Amenity> amenities, SeatCounts seats) {
        return new AdminRoomSummaryResponse(room.getId(), room.getCode(), room.getName(), room.getFloor(),
                room.getType(), OpeningHours.of(room), amenities, room.isActive(), seats.total(), seats.active(),
                room.getVersion(), room.getUpdatedAt());
    }
}

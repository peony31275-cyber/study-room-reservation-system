package com.studyroom.room;

import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Set;

/**
 * One room in full, as administrators see it, active or not: its data, its status, every seat with
 * its own version, and the room's version an update must name. Every administrative operation on a
 * room answers with it, so the client always holds the current version.
 */
record AdminRoomDetailsResponse(
        long id,
        String code,
        String name,
        int floor,
        RoomType roomType,
        @Schema(description = "Free text, or null when the room has none", nullable = true) String description,
        OpeningHours openingHours,
        @Schema(description = "The room's amenities, in a fixed order") Set<Amenity> amenities,
        @Schema(description = "Whether students can see the room") boolean active,
        @Schema(description = "Every seat of the room, retired ones included") long totalSeats,
        @Schema(description = "The seats in service: the room's capacity") long activeSeats,
        @Schema(description = "Every seat of the room, retired ones included, in natural label order (A2 before A10)")
        List<AdminSeatResponse> seats,
        @Schema(description = "Optimistic-locking version: send it back with the next update", example = "3")
        long version,
        Instant createdAt,
        @Schema(description = "When the room was last changed") Instant updatedAt) {

    AdminRoomDetailsResponse {
        amenities = AmenitySets.copyOf(amenities);
        seats = List.copyOf(seats);
    }

    /**
     * @param seats every seat of the room, in any order: they're listed in natural label order, and
     *              counted here
     */
    static AdminRoomDetailsResponse of(Room room, List<Seat> seats) {
        List<AdminSeatResponse> listed = seats.stream()
                .sorted(Comparator.comparing(Seat::getLabel, SeatLabels.NATURAL_ORDER))
                .map(AdminSeatResponse::of)
                .toList();
        long active = listed.stream().filter(AdminSeatResponse::active).count();
        return new AdminRoomDetailsResponse(room.getId(), room.getCode(), room.getName(), room.getFloor(),
                room.getType(), room.getDescription(), OpeningHours.of(room), room.getAmenities(), room.isActive(),
                listed.size(), active, listed, room.getVersion(), room.getCreatedAt(), room.getUpdatedAt());
    }
}

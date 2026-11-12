package com.studyroom.room;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotNull;
import java.time.LocalTime;

/**
 * A room's daily opening hours, as wall-clock times in the library's time zone. They never cross
 * midnight. In JSON each time is an ISO-8601 local time: responses always include the seconds, such
 * as {@code "08:00:00"}, and requests may leave them out ({@code "08:00"}).
 *
 * <p>The same shape in responses and in administrators' requests, where it's validated: both times
 * are required, whole minutes, and the closing time comes after the opening time
 * ({@link ValidOpeningHours}).
 */
@ValidOpeningHours
record OpeningHours(
        @Schema(type = "string", description = "Local time, HH:mm:ss (HH:mm in requests is fine too); a whole minute",
                example = "08:00:00")
        @NotNull(message = RoomInputRules.REQUIRED) LocalTime opensAt,
        @Schema(type = "string", description = "Local time, HH:mm:ss (HH:mm in requests is fine too); a whole minute, "
                + "after opensAt", example = "22:00:00")
        @NotNull(message = RoomInputRules.REQUIRED) LocalTime closesAt) {

    static OpeningHours of(Room room) {
        return new OpeningHours(room.getOpensAt(), room.getClosesAt());
    }
}

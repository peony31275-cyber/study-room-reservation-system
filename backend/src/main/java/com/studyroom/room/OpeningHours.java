package com.studyroom.room;

import io.swagger.v3.oas.annotations.media.Schema;
import java.time.LocalTime;

/**
 * A room's daily opening hours, as wall-clock times in the library's time zone. They never cross
 * midnight. In JSON each time is an ISO-8601 local time with seconds, such as {@code "08:00:00"}.
 */
record OpeningHours(
        @Schema(type = "string", description = "Local time, HH:mm:ss", example = "08:00:00") LocalTime opensAt,
        @Schema(type = "string", description = "Local time, HH:mm:ss; after opensAt", example = "22:00:00")
        LocalTime closesAt) {

    static OpeningHours of(Room room) {
        return new OpeningHours(room.getOpensAt(), room.getClosesAt());
    }
}

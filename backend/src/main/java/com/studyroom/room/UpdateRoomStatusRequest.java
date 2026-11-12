package com.studyroom.room;

import static com.studyroom.room.RoomInputRules.REQUIRED;
import static com.studyroom.room.RoomInputRules.VERSION_MESSAGE;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.PositiveOrZero;

/**
 * The body of {@code PATCH /api/v1/admin/rooms/{id}/status}: activate or deactivate a room.
 *
 * @param active  the new status. An inactive room disappears from the student API, seats and all,
 *                but nothing is deleted, and reactivating it brings it back as it was.
 * @param version the room's version the change is based on, as last read
 */
record UpdateRoomStatusRequest(
        @Schema(description = "true to open the room to students, false to hide it")
        @NotNull(message = REQUIRED) Boolean active,

        @Schema(description = "The room's version the change is based on, as last read", example = "3")
        @NotNull(message = REQUIRED)
        @PositiveOrZero(message = VERSION_MESSAGE)
        Long version) {
}

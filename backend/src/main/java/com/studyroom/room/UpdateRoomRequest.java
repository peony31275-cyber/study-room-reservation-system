package com.studyroom.room;

import static com.studyroom.room.RoomInputRules.FLOOR_MESSAGE;
import static com.studyroom.room.RoomInputRules.HIGHEST_FLOOR;
import static com.studyroom.room.RoomInputRules.LOWEST_FLOOR;
import static com.studyroom.room.RoomInputRules.REQUIRED;
import static com.studyroom.room.RoomInputRules.VERSION_MESSAGE;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Null;
import jakarta.validation.constraints.PositiveOrZero;
import java.util.Set;

/**
 * The body of {@code PATCH /api/v1/admin/rooms/{id}}: a partial update. Every field except
 * {@code version} is optional; one left out, or {@code null}, keeps its current value. The fields
 * given follow the same rules as when creating a room, and are normalized the same way.
 *
 * <ul>
 *   <li><strong>{@code version}</strong> is required: the version of the room the change is based
 *       on, as last read. If the room has changed since, the update is refused with 409 and nothing
 *       is written.</li>
 *   <li><strong>{@code description}</strong>: an empty or blank text removes it.</li>
 *   <li><strong>{@code openingHours}</strong>: both times, always; they're one rule. New hours must
 *       still hold every confirmed or checked-in reservation of the room that hasn't ended, or the
 *       whole request is refused with 409 {@code OPENING_HOURS_CONFLICT}.</li>
 *   <li><strong>{@code amenities}</strong>: the complete new set, not additions; {@code []} removes
 *       them all.</li>
 *   <li><strong>{@code active}</strong> exists only to be rejected: a room is activated and
 *       deactivated with {@code PATCH /api/v1/admin/rooms/{id}/status}. Quietly ignoring it would
 *       leave a room visible that the client meant to hide, so it's a validation error with a
 *       message that points there. Any member the request doesn't have at all is rejected as well
 *       (400 {@code MALFORMED_REQUEST}), as in every request body of this API.</li>
 * </ul>
 */
record UpdateRoomRequest(
        @Schema(description = "A new code. " + RoomInputRules.CODE_DOC, example = "L2-Q05")
        @RoomCode String code,

        @Schema(description = "A new name. " + RoomInputRules.NAME_DOC, example = "West Reading Room")
        @RoomName String name,

        @Min(value = LOWEST_FLOOR, message = FLOOR_MESSAGE)
        @Max(value = HIGHEST_FLOOR, message = FLOOR_MESSAGE)
        Integer floor,

        RoomType roomType,

        @Schema(description = "A new description; an empty text removes it. " + RoomInputRules.DESCRIPTION_DOC)
        @RoomDescription String description,

        @Schema(description = "New opening hours: always both times") @Valid OpeningHours openingHours,

        @Schema(description = "The complete new set of amenities; [] removes them all") Set<Amenity> amenities,

        @Schema(description = "The room's version the change is based on, as last read", example = "3")
        @NotNull(message = REQUIRED)
        @PositiveOrZero(message = VERSION_MESSAGE)
        Long version,

        @Schema(hidden = true)
        @Null(message = "can't be changed here: use PATCH /api/v1/admin/rooms/<id>/status")
        Object active) {

    UpdateRoomRequest {
        code = RoomInputRules.normalizeIdentifier(code);
        name = RoomInputRules.strip(name);
        description = RoomInputRules.strip(description);
    }
}

package com.studyroom.room;

import static com.studyroom.room.RoomInputRules.FLOOR_MESSAGE;
import static com.studyroom.room.RoomInputRules.HIGHEST_FLOOR;
import static com.studyroom.room.RoomInputRules.LOWEST_FLOOR;
import static com.studyroom.room.RoomInputRules.REQUIRED;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import java.util.Set;

/**
 * The body of {@code POST /api/v1/admin/rooms}.
 *
 * <p>Text is normalized here, before validation, so the rules check exactly what will be stored:
 * the code as {@link Room#normalizeCode} stores it (trimmed, upper-cased), the name and description
 * trimmed. A blank description means none.
 *
 * @param active whether students can see the room at once; {@code null} means {@code true}. A room
 *               created inactive can be prepared, seats and all, before it opens.
 */
record CreateRoomRequest(
        @Schema(description = RoomInputRules.CODE_DOC, example = "L2-Q05")
        @NotNull(message = REQUIRED) @RoomCode String code,

        @Schema(description = RoomInputRules.NAME_DOC, example = "West Reading Room")
        @NotNull(message = REQUIRED) @RoomName String name,

        @Schema(example = "2")
        @NotNull(message = REQUIRED)
        @Min(value = LOWEST_FLOOR, message = FLOOR_MESSAGE)
        @Max(value = HIGHEST_FLOOR, message = FLOOR_MESSAGE)
        Integer floor,

        @NotNull(message = REQUIRED) RoomType roomType,

        @Schema(description = "Optional. " + RoomInputRules.DESCRIPTION_DOC, nullable = true,
                example = "Silent desks along the west windows.")
        @RoomDescription String description,

        @NotNull(message = REQUIRED) @Valid OpeningHours openingHours,

        @Schema(description = "The room's amenities; none if left out") Set<Amenity> amenities,

        @Schema(description = "Whether students can see the room at once. Create it inactive to add its seats "
                + "before it opens.", defaultValue = "true")
        Boolean active) {

    CreateRoomRequest {
        code = RoomInputRules.normalizeIdentifier(code);
        name = RoomInputRules.strip(name);
        description = RoomInputRules.strip(description);
    }

    /** The amenities to give the room: none when the field was left out. */
    Set<Amenity> amenitiesOrNone() {
        return amenities == null ? Set.of() : amenities;
    }

    /** Whether the room starts active: yes unless the request says otherwise. */
    boolean startsActive() {
        return active == null || active;
    }
}

package com.studyroom.room;

import static com.studyroom.room.RoomInputRules.REQUIRED;
import static com.studyroom.room.RoomInputRules.VERSION_MESSAGE;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Null;
import jakarta.validation.constraints.PositiveOrZero;

/**
 * The body of {@code PATCH /api/v1/admin/seats/{id}}: a partial update. Every field except
 * {@code version} is optional; one left out, or {@code null}, keeps its current value.
 *
 * <ul>
 *   <li><strong>{@code version}</strong> is required: the seat's version the change is based on.</li>
 *   <li><strong>{@code label}</strong> is normalized like a new seat's, and must stay unique within
 *       the room.</li>
 *   <li><strong>{@code active}</strong> {@code false} retires the seat; {@code true} puts it back in
 *       service. Seats are never deleted.</li>
 *   <li><strong>{@code roomId}</strong> exists only to be rejected: a seat stays in its room for
 *       life, because reservations will refer to it. Retire it and create a new one in the other
 *       room instead. Any member the request doesn't have at all is rejected as well (400
 *       {@code MALFORMED_REQUEST}), as in every request body of this API.</li>
 * </ul>
 */
record UpdateSeatRequest(
        @Schema(description = "A new label. " + RoomInputRules.LABEL_DOC, example = "A12")
        @SeatLabel String label,

        Boolean hasPowerOutlet,

        Boolean nearWindow,

        @Schema(description = "false retires the seat, true puts it back in service") Boolean active,

        @Schema(description = "The seat's version the change is based on, as last read", example = "0")
        @NotNull(message = REQUIRED)
        @PositiveOrZero(message = VERSION_MESSAGE)
        Long version,

        @Schema(hidden = true)
        @Null(message = "can't be changed: a seat stays in its room for life")
        Object roomId) {

    UpdateSeatRequest {
        label = RoomInputRules.normalizeIdentifier(label);
    }
}

package com.studyroom.room;

import static com.studyroom.room.RoomInputRules.MAX_NEW_SEATS;
import static com.studyroom.room.RoomInputRules.NEW_SEATS_MESSAGE;
import static com.studyroom.room.RoomInputRules.REQUIRED;

import io.swagger.v3.oas.annotations.media.ArraySchema;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.util.List;

/**
 * The body of {@code POST /api/v1/admin/rooms/{id}/seats}: new seats for one room, created together
 * or not at all.
 *
 * <p>Labels are normalized like {@link Seat#normalizeLabel} (trimmed, upper-cased) before
 * validation, and must be distinct within the request in that form ({@link DistinctSeatLabels}):
 * {@code a1} and {@code A1} are the same label. Whether they're free in the room is decided by the
 * database when the seats are inserted.
 */
@DistinctSeatLabels
record CreateSeatsRequest(
        @ArraySchema(minItems = 1, maxItems = MAX_NEW_SEATS,
                arraySchema = @Schema(description = "The seats to create, 1 to " + MAX_NEW_SEATS + ", with distinct labels"))
        @NotNull(message = REQUIRED)
        @Size(min = 1, max = MAX_NEW_SEATS, message = NEW_SEATS_MESSAGE)
        List<@NotNull(message = REQUIRED) @Valid NewSeat> seats) {

    /**
     * One seat to create. It starts in service.
     *
     * @param hasPowerOutlet {@code null} means {@code false}
     * @param nearWindow     {@code null} means {@code false}
     */
    record NewSeat(
            @Schema(description = RoomInputRules.LABEL_DOC, example = "A1")
            @NotNull(message = REQUIRED) @SeatLabel String label,

            @Schema(defaultValue = "false") Boolean hasPowerOutlet,

            @Schema(defaultValue = "false") Boolean nearWindow) {

        NewSeat {
            label = RoomInputRules.normalizeIdentifier(label);
        }

        Seat toSeat(Room room) {
            return new Seat(room, label, Boolean.TRUE.equals(hasPowerOutlet), Boolean.TRUE.equals(nearWindow));
        }
    }
}

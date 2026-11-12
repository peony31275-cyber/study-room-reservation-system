package com.studyroom.reservation;

import com.studyroom.common.web.IsoOffsetDateTimeDeserializer;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import java.time.OffsetDateTime;
import tools.jackson.databind.annotation.JsonDeserialize;

/**
 * The body of {@code POST /api/v1/reservations}: which seat, from when to when. Nothing else.
 *
 * <p>The reservation always belongs to the caller, whose identity comes from the access token. A
 * body that names a user, a status or any other member this record doesn't have is refused before
 * anything happens (400 {@code MALFORMED_REQUEST}, naming the member), because request bodies are
 * read strictly ({@code application.yml}).
 *
 * <p>Both times are ISO-8601 timestamps with an explicit UTC offset, such as
 * {@code 2026-11-20T10:00:00-08:00} or {@code 2026-11-20T18:00:00Z}: the same instant. A timestamp
 * without an offset, or a number, is refused ({@link IsoOffsetDateTimeDeserializer}), since neither
 * says which instant the client meant. The booking rules ({@link BookingPolicy}) then apply to the
 * instants.
 */
record CreateReservationRequest(
        @Schema(description = "The seat to reserve: an active seat of an active room", example = "12")
        @NotNull(message = "must not be null") @Positive(message = "must be positive") Long seatId,

        @Schema(type = "string", format = "date-time", description = "The first instant of the reservation, with an "
                + "explicit offset; on the booking slot grid of the library's time zone", example = "2026-11-20T10:00:00-08:00")
        @JsonDeserialize(using = IsoOffsetDateTimeDeserializer.class)
        @NotNull(message = "must not be null") OffsetDateTime startTime,

        @Schema(type = "string", format = "date-time", description = "The end of the reservation (excluded), with an "
                + "explicit offset; after startTime, on the slot grid", example = "2026-11-20T12:00:00-08:00")
        @JsonDeserialize(using = IsoOffsetDateTimeDeserializer.class)
        @NotNull(message = "must not be null") OffsetDateTime endTime) {
}

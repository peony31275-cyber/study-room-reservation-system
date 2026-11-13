package com.studyroom.availability;

import static org.springframework.http.MediaType.APPLICATION_PROBLEM_JSON_VALUE;

import com.studyroom.common.web.ProblemSchema;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.time.OffsetDateTime;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Seat availability for an interval: which seats of an active room are free. Any signed-in user.
 * Documented with the room browsing operations, whose path it extends.
 */
@RestController
@RequestMapping("/api/v1/rooms")
@Tag(name = "Rooms")
@ApiResponse(responseCode = "401", description = "No access token, or an invalid one, or its account is disabled or deleted",
        content = @Content(mediaType = APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(ref = ProblemSchema.REF)))
class AvailabilityController {

    private final AvailabilityService availability;

    AvailabilityController(AvailabilityService availability) {
        this.availability = availability;
    }

    @Operation(summary = "List a room's seats that are free for an interval", description = """
            The room's active seats without a confirmed or checked-in reservation overlapping the half-open \
            interval [startTime, endTime). A reservation that ends at startTime, or starts at endTime, \
            doesn't overlap. The interval must follow the booking rules, as a booking's does. \
            Informational: a seat listed here can be taken a moment later; only the booking decides. \
            Where the optional Redis cache is on, the answer can come from it: every change the service \
            commits invalidates it at once, and an answer that missed an invalidation (Redis unreachable \
            when it was due) lives at most the cache's TTL, 15 seconds by default. \
            In a query string, encode a + offset as %2B.""")
    @ApiResponse(responseCode = "200", description = "The free seats, in natural label order", useReturnTypeSchema = true)
    @ApiResponse(responseCode = "400", description = "INVALID_PARAMETER: the id isn't an integer, or a time is missing or "
            + "isn't an ISO-8601 timestamp with an offset; INVALID_TIME_RANGE, RESERVATION_TOO_LONG, START_TIME_IN_PAST, "
            + "BEYOND_BOOKING_HORIZON, OUTSIDE_OPENING_HOURS, as for a booking",
            content = @Content(mediaType = APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(ref = ProblemSchema.REF)))
    @ApiResponse(responseCode = "404", description = "RESOURCE_NOT_FOUND, for an unknown room and an inactive one alike",
            content = @Content(mediaType = APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(ref = ProblemSchema.REF)))
    @GetMapping("/{id}/availability")
    RoomAvailabilityResponse getAvailability(
            @Parameter(description = "The room's id") @PathVariable long id,
            @Parameter(description = "The start of the interval: ISO-8601 with an offset", example = "2026-11-20T10:00:00-08:00")
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) OffsetDateTime startTime,
            @Parameter(description = "The end of the interval, excluded: ISO-8601 with an offset", example = "2026-11-20T12:00:00-08:00")
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) OffsetDateTime endTime) {
        return availability.findAvailableSeats(id, startTime.toInstant(), endTime.toInstant());
    }
}

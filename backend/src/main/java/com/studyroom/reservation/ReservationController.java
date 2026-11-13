package com.studyroom.reservation;

import static org.springframework.http.MediaType.APPLICATION_PROBLEM_JSON_VALUE;

import com.studyroom.common.web.PageResponse;
import com.studyroom.common.web.ProblemSchema;
import com.studyroom.security.CurrentUser;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.headers.Header;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Pattern;
import java.net.URI;
import java.time.OffsetDateTime;
import java.util.List;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.support.ServletUriComponentsBuilder;

/**
 * The caller's own reservations: book a seat, list them, read one, cancel one, check in to one. Every signed-in user
 * may use it, for themselves only: whose reservation it is comes from the access token, never from
 * the request, and another user's reservation answers 404, like one that doesn't exist.
 *
 * <p>Bodies and parameters are validated before the services run (400). Times are ISO-8601 with an
 * explicit offset; in a query string, encode a {@code +} offset as {@code %2B}.
 */
@RestController
@RequestMapping("/api/v1/reservations")
@Tag(name = ReservationController.TAG, description = "Booking seats, and the caller's own reservations: any signed-in user")
@ApiResponse(responseCode = "401", description = "No access token, or an invalid one, or its account is disabled or deleted",
        content = @Content(mediaType = APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(ref = ProblemSchema.REF)))
class ReservationController {

    static final String TAG = "Reservations";
    static final String DEFAULT_PAGE_SIZE = "10";
    static final int MAX_PAGE_SIZE = 50;
    /** Keeps {@code OFFSET} bounded, as in room browsing. */
    static final int MAX_PAGE = 10_000;

    private final BookingService bookings;
    private final ReservationService reservations;

    ReservationController(BookingService bookings, ReservationService reservations) {
        this.bookings = bookings;
        this.reservations = reservations;
    }

    @Operation(summary = "Book a seat", description = """
            Reserves the seat for the caller, for the half-open interval [startTime, endTime). The rules, \
            in the library's time zone where local time matters, with the default settings \
            (studyroom.booking.*): times on the 30-minute grid; at most 4 hours; not in the past; starting \
            at most 7 days ahead; within the room's opening hours on one day; at most 3 reservations that \
            haven't ended per user. Whether the seat and the caller are free is decided by PostgreSQL when \
            the reservation is inserted, so two requests for the same seat and time can never both succeed. \
            A request the database aborts for a transient reason (a deadlock) is retried by the server; if \
            it still can't be completed, it gets 503 and changed nothing.""")
    @ApiResponse(responseCode = "201", description = "The new reservation, CONFIRMED; its URL is in the Location header",
            useReturnTypeSchema = true, headers = @Header(name = HttpHeaders.LOCATION, description = "The new reservation's URL",
                    schema = @Schema(type = "string", format = "uri", example = "http://localhost:8080/api/v1/reservations/42")))
    @ApiResponse(responseCode = "400", description = "VALIDATION_FAILED, with fieldErrors; MALFORMED_REQUEST for a body that "
            + "isn't valid JSON, has a value of the wrong type (such as a timestamp without an offset) or an unknown field, "
            + "a userId or status among them; INVALID_TIME_RANGE (the end isn't after the start, or a time is off the slot "
            + "grid), RESERVATION_TOO_LONG, START_TIME_IN_PAST, BEYOND_BOOKING_HORIZON, OUTSIDE_OPENING_HOURS",
            content = @Content(mediaType = APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(ref = ProblemSchema.REF)))
    @ApiResponse(responseCode = "404", description = "RESOURCE_NOT_FOUND: no active seat of an active room has this id",
            content = @Content(mediaType = APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(ref = ProblemSchema.REF)))
    @ApiResponse(responseCode = "409", description = "SEAT_ALREADY_RESERVED: the seat is taken for part of the time; "
            + "OVERLAPPING_RESERVATION: the caller has another reservation then; RESERVATION_LIMIT_REACHED: the caller "
            + "already has the most reservations allowed. Nothing was saved.",
            content = @Content(mediaType = APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(ref = ProblemSchema.REF)))
    @ApiResponse(responseCode = "503", description = "TEMPORARILY_UNAVAILABLE: the database kept aborting the booking for "
            + "a transient reason (a deadlock) through every retry. Nothing was saved; send it again after Retry-After.",
            headers = @Header(name = HttpHeaders.RETRY_AFTER, description = "Seconds to wait", schema = @Schema(type = "integer")),
            content = @Content(mediaType = APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(ref = ProblemSchema.REF)))
    @PostMapping
    ResponseEntity<ReservationResponse> book(@Valid @RequestBody CreateReservationRequest request, CurrentUser caller) {
        ReservationResponse created = bookings.book(request, caller);
        URI location = ServletUriComponentsBuilder.fromCurrentRequest().path("/{id}").buildAndExpand(created.id()).toUri();
        return ResponseEntity.created(location).body(created);
    }

    @Operation(summary = "List the caller's reservations", description = """
            The caller's reservations only, of every status unless `status` selects some. `from` and `to` \
            keep those that overlap the window [from, to): ending after `from`, starting before `to`; for \
            the ones still to come, pass the current time as `from`. Paged and sorted by PostgreSQL; ties \
            are broken by id, in the same direction.""")
    @ApiResponse(responseCode = "200", description = "One page of the caller's reservations; empty content past the last page",
            useReturnTypeSchema = true)
    @ApiResponse(responseCode = "400", description = "INVALID_PARAMETER for a value of the wrong type (a timestamp without "
            + "an offset, an unknown status); VALIDATION_FAILED, with fieldErrors, for a value out of range or an unsupported "
            + "sort; INVALID_TIME_RANGE when `to` isn't after `from`",
            content = @Content(mediaType = APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(ref = ProblemSchema.REF)))
    @GetMapping("/my")
    PageResponse<ReservationResponse> listMine(
            @Parameter(description = "A status to include. Repeat the parameter for several: status=CONFIRMED&status=CHECKED_IN")
            @RequestParam(name = "status", required = false) List<ReservationStatus> statuses,
            @Parameter(description = "Only reservations that end after this instant (ISO-8601, with an offset)")
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) OffsetDateTime from,
            @Parameter(description = "Only reservations that start before this instant (ISO-8601, with an offset)")
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) OffsetDateTime to,
            @Parameter(description = "Page number, from 0")
            @RequestParam(defaultValue = "0") @Min(0) @Max(MAX_PAGE) int page,
            @Parameter(description = "Reservations per page")
            @RequestParam(defaultValue = DEFAULT_PAGE_SIZE) @Min(1) @Max(MAX_PAGE_SIZE) int size,
            @Parameter(description = "startTime or createdAt, optionally followed by ,asc or ,desc")
            @RequestParam(defaultValue = ReservationSort.DEFAULT)
            @Pattern(regexp = ReservationSort.PATTERN, message = ReservationSort.INVALID_MESSAGE) String sort,
            CurrentUser caller) {
        ReservationSearchCriteria criteria = ReservationSearchCriteria.of(null, null, null, statuses, from, to);
        return PageResponse.of(reservations.listOwn(caller, criteria, page, size, ReservationSort.parse(sort)));
    }

    @Operation(summary = "Get one of the caller's reservations")
    @ApiResponse(responseCode = "200", description = "The reservation", useReturnTypeSchema = true)
    @ApiResponse(responseCode = "400", description = "INVALID_PARAMETER: the id isn't an integer",
            content = @Content(mediaType = APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(ref = ProblemSchema.REF)))
    @ApiResponse(responseCode = "404", description = "RESOURCE_NOT_FOUND, for an unknown id and another user's reservation alike",
            content = @Content(mediaType = APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(ref = ProblemSchema.REF)))
    @GetMapping("/{id}")
    ReservationResponse getMine(@Parameter(description = "The reservation's id") @PathVariable long id, CurrentUser caller) {
        return reservations.getOwn(id, caller);
    }

    @Operation(summary = "Cancel one of the caller's reservations", description = """
            A CONFIRMED reservation can be cancelled until 15 minutes before it starts, exclusive (the \
            default studyroom.booking.cancellation-cutoff). It becomes CANCELLED and stays in the caller's \
            history; its time is free again at once. Nothing is deleted.""")
    @ApiResponse(responseCode = "200", description = "The reservation, now CANCELLED", useReturnTypeSchema = true)
    @ApiResponse(responseCode = "400", description = "INVALID_PARAMETER: the id isn't an integer",
            content = @Content(mediaType = APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(ref = ProblemSchema.REF)))
    @ApiResponse(responseCode = "404", description = "RESOURCE_NOT_FOUND, for an unknown id and another user's reservation alike",
            content = @Content(mediaType = APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(ref = ProblemSchema.REF)))
    @ApiResponse(responseCode = "409", description = "RESERVATION_NOT_CANCELLABLE: it isn't CONFIRMED (already cancelled, "
            + "checked in, completed or a no-show); CANCELLATION_DEADLINE_PASSED: it starts too soon; "
            + "OPTIMISTIC_LOCK_CONFLICT: it was changed at the same moment. Nothing was changed.",
            content = @Content(mediaType = APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(ref = ProblemSchema.REF)))
    @DeleteMapping("/{id}")
    ReservationResponse cancelMine(@Parameter(description = "The reservation's id") @PathVariable long id, CurrentUser caller) {
        return reservations.cancelOwn(id, caller);
    }

    @Operation(summary = "Check in to one of the caller's reservations", description = """
            A CONFIRMED reservation can be checked in to from 15 minutes before its start to 15 minutes \
            after it, both instants included, and never once it has ended (the defaults: \
            studyroom.booking.check-in.*, in elapsed time). It becomes CHECKED_IN, with the time recorded, \
            and keeps its seat until it ends; then the lifecycle job records it as COMPLETED. A reservation \
            not checked in to when its window closes becomes NO_SHOW, and the rest of its time is free \
            again for anyone. No request body; nothing but the status, the check-in time and the version \
            changes.""")
    @ApiResponse(responseCode = "200", description = "The reservation, now CHECKED_IN, with its new version",
            useReturnTypeSchema = true)
    @ApiResponse(responseCode = "400", description = "INVALID_PARAMETER: the id isn't an integer",
            content = @Content(mediaType = APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(ref = ProblemSchema.REF)))
    @ApiResponse(responseCode = "404", description = "RESOURCE_NOT_FOUND, for an unknown id and another user's reservation alike",
            content = @Content(mediaType = APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(ref = ProblemSchema.REF)))
    @ApiResponse(responseCode = "409", description = "CHECK_IN_TOO_EARLY: the window hasn't opened yet; CHECK_IN_TOO_LATE: "
            + "it has closed, or the reservation has ended; INVALID_STATUS_TRANSITION: it isn't CONFIRMED (already checked "
            + "in, cancelled, completed or a no-show); OPTIMISTIC_LOCK_CONFLICT: it was changed at the same moment, by the "
            + "lifecycle job or an administrator. Nothing was changed.",
            content = @Content(mediaType = APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(ref = ProblemSchema.REF)))
    @PostMapping("/{id}/check-in")
    ReservationResponse checkInMine(@Parameter(description = "The reservation's id") @PathVariable long id, CurrentUser caller) {
        return reservations.checkInOwn(id, caller);
    }
}

package com.studyroom.reservation;

import static org.springframework.http.MediaType.APPLICATION_PROBLEM_JSON_VALUE;

import com.studyroom.common.web.PageResponse;
import com.studyroom.common.web.ProblemSchema;
import com.studyroom.security.CurrentUser;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import java.time.OffsetDateTime;
import java.util.List;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Every user's reservations, for administrators: search them, and cancel one. Only {@code ADMIN}s
 * get past the security rules: students get 403, anonymous requests 401.
 */
@RestController
@RequestMapping("/api/v1/admin/reservations")
@Tag(name = AdminReservationController.TAG, description = "Every user's reservations: administrators only")
@ApiResponse(responseCode = "401", description = "No access token, or an invalid one, or its account is disabled or deleted",
        content = @Content(mediaType = APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(ref = ProblemSchema.REF)))
@ApiResponse(responseCode = "403", description = "ACCESS_DENIED: the account isn't an administrator",
        content = @Content(mediaType = APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(ref = ProblemSchema.REF)))
class AdminReservationController {

    static final String TAG = "Reservation administration";
    /** A cancellation reason: one line, at most the column's 255 characters. */
    static final String REASON_PATTERN = "\\P{Cc}*";

    private final ReservationAdministrationService reservations;

    AdminReservationController(ReservationAdministrationService reservations) {
        this.reservations = reservations;
    }

    @Operation(summary = "Search every user's reservations", description = """
            Every reservation unless the filters narrow it down; each filter given must hold. `from` and \
            `to` keep the reservations that overlap the window [from, to). To see what blocks a room's \
            deactivation: roomId, status=CONFIRMED&status=CHECKED_IN, and the current time as `from`.""")
    @ApiResponse(responseCode = "200", description = "One page of reservations, with their owners; empty content past the last page",
            useReturnTypeSchema = true)
    @ApiResponse(responseCode = "400", description = "INVALID_PARAMETER for a value of the wrong type; VALIDATION_FAILED, "
            + "with fieldErrors, for a value out of range or an unsupported sort; INVALID_TIME_RANGE when `to` isn't after `from`",
            content = @Content(mediaType = APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(ref = ProblemSchema.REF)))
    @GetMapping
    PageResponse<AdminReservationResponse> search(
            @Parameter(description = "Only this user's reservations")
            @RequestParam(required = false) @Positive Long userId,
            @Parameter(description = "Only reservations of this room's seats")
            @RequestParam(required = false) @Positive Long roomId,
            @Parameter(description = "Only this seat's reservations")
            @RequestParam(required = false) @Positive Long seatId,
            @Parameter(description = "A status to include. Repeat the parameter for several.")
            @RequestParam(name = "status", required = false) List<ReservationStatus> statuses,
            @Parameter(description = "Only reservations that end after this instant (ISO-8601, with an offset)")
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) OffsetDateTime from,
            @Parameter(description = "Only reservations that start before this instant (ISO-8601, with an offset)")
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) OffsetDateTime to,
            @Parameter(description = "Page number, from 0")
            @RequestParam(defaultValue = "0") @Min(0) @Max(ReservationController.MAX_PAGE) int page,
            @Parameter(description = "Reservations per page")
            @RequestParam(defaultValue = ReservationController.DEFAULT_PAGE_SIZE) @Min(1)
            @Max(ReservationController.MAX_PAGE_SIZE) int size,
            @Parameter(description = "startTime or createdAt, optionally followed by ,asc or ,desc")
            @RequestParam(defaultValue = ReservationSort.DEFAULT)
            @Pattern(regexp = ReservationSort.PATTERN, message = ReservationSort.INVALID_MESSAGE) String sort) {
        ReservationSearchCriteria criteria = ReservationSearchCriteria.of(userId, roomId, seatId, statuses, from, to);
        return PageResponse.of(reservations.search(criteria, page, size, ReservationSort.parse(sort)));
    }

    @Operation(summary = "Cancel any user's reservation", description = """
            A CONFIRMED reservation that hasn't ended can be cancelled, even after its owner's cutoff or \
            once it has started. It becomes CANCELLED, recording the administrator and the reason, and stays \
            as history: its owner sees that an administrator cancelled it, and why. Its time is free again \
            at once. Nothing is deleted.""")
    @ApiResponse(responseCode = "200", description = "The reservation, now CANCELLED", useReturnTypeSchema = true)
    @ApiResponse(responseCode = "400", description = "INVALID_PARAMETER: the id isn't an integer; VALIDATION_FAILED, with "
            + "fieldErrors, for a reason that's too long or has control characters",
            content = @Content(mediaType = APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(ref = ProblemSchema.REF)))
    @ApiResponse(responseCode = "404", description = "RESOURCE_NOT_FOUND: no reservation has this id",
            content = @Content(mediaType = APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(ref = ProblemSchema.REF)))
    @ApiResponse(responseCode = "409", description = "RESERVATION_NOT_CANCELLABLE: it isn't CONFIRMED, or it has ended; "
            + "OPTIMISTIC_LOCK_CONFLICT: it was changed at the same moment. Nothing was changed.",
            content = @Content(mediaType = APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(ref = ProblemSchema.REF)))
    @DeleteMapping("/{id}")
    AdminReservationResponse cancel(@Parameter(description = "The reservation's id") @PathVariable long id,
            @Parameter(description = "Why, for its owner to read: one line, at most 255 characters")
            @RequestParam(required = false) @Size(max = 255, message = "must be at most 255 characters")
            @Pattern(regexp = REASON_PATTERN, message = "must not contain control characters, such as line breaks or tabs")
            String reason,
            CurrentUser admin) {
        return reservations.cancel(id, reason, admin);
    }
}

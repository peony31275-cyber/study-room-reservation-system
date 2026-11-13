package com.studyroom.room;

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
import java.util.List;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.support.ServletUriComponentsBuilder;

/**
 * Room management for administrators: every room, active or not, created, changed, activated and
 * deactivated, and seats added in batches. Nothing is ever deleted; there's no {@code DELETE}.
 *
 * <p>Every update names the version it's based on, and a stale one gets 409
 * {@code OPTIMISTIC_LOCK_CONFLICT}. Every response that describes a room carries its current version.
 * Bodies and parameters are validated before the service is called (400). Only {@code ADMIN}s get
 * past the security rules: students get 403, anonymous requests 401.
 */
@RestController
@RequestMapping("/api/v1/admin/rooms")
@Tag(name = AdminRoomController.TAG, description = "Room and seat management: administrators only")
@ApiResponse(responseCode = "401", description = "No access token, or an invalid one, or its account is disabled or deleted",
        content = @Content(mediaType = APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(ref = ProblemSchema.REF)))
@ApiResponse(responseCode = "403", description = "ACCESS_DENIED: the account isn't an administrator",
        content = @Content(mediaType = APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(ref = ProblemSchema.REF)))
class AdminRoomController {

    /** The tag of every administration operation, rooms and seats alike. */
    static final String TAG = "Room administration";

    private final RoomAdministrationService rooms;

    AdminRoomController(RoomAdministrationService rooms) {
        this.rooms = rooms;
    }

    @Operation(summary = "List rooms, active or not", description = """
            Every room, including inactive ones, unless `active` selects one status. The other filters, \
            the paging and the sorting work exactly as in GET /api/v1/rooms.""")
    @ApiResponse(responseCode = "200", description = "One page of rooms; empty content past the last page",
            useReturnTypeSchema = true)
    @ApiResponse(responseCode = "400", description = "INVALID_PARAMETER for a value of the wrong type; "
            + "VALIDATION_FAILED, with fieldErrors, for a value out of range or an unsupported sort",
            content = @Content(mediaType = APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(ref = ProblemSchema.REF)))
    @GetMapping
    PageResponse<AdminRoomSummaryResponse> searchRooms(
            @Parameter(description = "true for active rooms only, false for inactive ones only; both if left out")
            @RequestParam(required = false) Boolean active,
            @Parameter(description = "Exact floor number")
            @RequestParam(required = false) @Min(Short.MIN_VALUE) @Max(Short.MAX_VALUE) Integer floor,
            @Parameter(description = "Room type")
            @RequestParam(required = false) RoomType type,
            @Parameter(description = "An amenity the room must have. Repeat the parameter to require several.")
            @RequestParam(name = "amenity", required = false) List<Amenity> amenities,
            @Parameter(description = "Minimum number of active seats")
            @RequestParam(required = false) @Min(0) Integer minSeats,
            @Parameter(description = "Page number, from 0")
            @RequestParam(defaultValue = "0") @Min(0) @Max(RoomController.MAX_PAGE) int page,
            @Parameter(description = "Rooms per page")
            @RequestParam(defaultValue = RoomController.DEFAULT_PAGE_SIZE) @Min(1) @Max(RoomController.MAX_PAGE_SIZE) int size,
            @Parameter(description = "name, code, floor or type, optionally followed by ,asc (the default) or ,desc")
            @RequestParam(defaultValue = RoomSort.DEFAULT)
            @Pattern(regexp = RoomSort.PATTERN, message = RoomSort.INVALID_MESSAGE) String sort) {
        RoomSearchCriteria criteria = RoomSearchCriteria.of(floor, type, amenities, minSeats);
        return PageResponse.of(rooms.search(criteria, active, page, size, RoomSort.parse(sort)));
    }

    @Operation(summary = "Get a room, active or not, with all its seats")
    @ApiResponse(responseCode = "200", description = "The room, its seats (retired ones included) and its version",
            useReturnTypeSchema = true)
    @ApiResponse(responseCode = "400", description = "INVALID_PARAMETER: the id isn't an integer",
            content = @Content(mediaType = APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(ref = ProblemSchema.REF)))
    @ApiResponse(responseCode = "404", description = "RESOURCE_NOT_FOUND: no room has this id",
            content = @Content(mediaType = APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(ref = ProblemSchema.REF)))
    @GetMapping("/{id}")
    AdminRoomDetailsResponse getRoom(@Parameter(description = "The room's id") @PathVariable long id) {
        return rooms.getRoom(id);
    }

    @Operation(summary = "Create a room", description = """
            The room starts with version 0, without seats (add them with POST /api/v1/admin/rooms/{id}/seats), \
            and active unless `active` is false. The code is stored upper-case and must be unique.""")
    @ApiResponse(responseCode = "201", description = "The new room; its URL is in the Location header",
            useReturnTypeSchema = true, headers = @Header(name = HttpHeaders.LOCATION, description = "The new room's URL",
                    schema = @Schema(type = "string", format = "uri", example = "http://localhost:8080/api/v1/admin/rooms/11")))
    @ApiResponse(responseCode = "400", description = "VALIDATION_FAILED, with fieldErrors; MALFORMED_REQUEST for a body "
            + "that isn't valid JSON, has a value of the wrong type or an unknown field",
            content = @Content(mediaType = APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(ref = ProblemSchema.REF)))
    @ApiResponse(responseCode = "409", description = "DUPLICATE_ROOM_CODE: another room has this code",
            content = @Content(mediaType = APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(ref = ProblemSchema.REF)))
    @PostMapping
    ResponseEntity<AdminRoomDetailsResponse> createRoom(@Valid @RequestBody CreateRoomRequest request,
            CurrentUser admin) {
        AdminRoomDetailsResponse created = rooms.createRoom(request, admin);
        URI location = ServletUriComponentsBuilder.fromCurrentRequest().path("/{id}").buildAndExpand(created.id()).toUri();
        return ResponseEntity.created(location).body(created);
    }

    @Operation(summary = "Change a room", description = """
            A partial update: fields left out keep their values, and `version` must be the room's current \
            version. `amenities` replaces the whole set; an empty `description` removes it; `openingHours` \
            needs both times. New opening hours must still hold every confirmed or checked-in reservation of \
            the room that hasn't ended, in the library's local time: if one would start before the new \
            opening time or end after the new closing time, the whole request is refused, and reservations \
            are never cancelled or moved automatically. The status is changed with PATCH \
            /api/v1/admin/rooms/{id}/status. A change increments the version; a request that changes nothing \
            keeps it.""")
    @ApiResponse(responseCode = "200", description = "The room as changed, with its new version", useReturnTypeSchema = true)
    @ApiResponse(responseCode = "400", description = "VALIDATION_FAILED, with fieldErrors; MALFORMED_REQUEST for a body "
            + "that isn't valid JSON, has a value of the wrong type or an unknown field",
            content = @Content(mediaType = APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(ref = ProblemSchema.REF)))
    @ApiResponse(responseCode = "404", description = "RESOURCE_NOT_FOUND: no room has this id",
            content = @Content(mediaType = APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(ref = ProblemSchema.REF)))
    @ApiResponse(responseCode = "409", description = "OPTIMISTIC_LOCK_CONFLICT: the room changed since `version` was read; "
            + "DUPLICATE_ROOM_CODE: another room has the new code; OPENING_HOURS_CONFLICT: the new opening hours "
            + "would leave out a confirmed or checked-in reservation that hasn't ended. Nothing was changed.",
            content = @Content(mediaType = APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(ref = ProblemSchema.REF)))
    @PatchMapping("/{id}")
    AdminRoomDetailsResponse updateRoom(@Parameter(description = "The room's id") @PathVariable long id,
            @Valid @RequestBody UpdateRoomRequest request, CurrentUser admin) {
        return rooms.updateRoom(id, request, admin);
    }

    @Operation(summary = "Activate or deactivate a room", description = """
            An inactive room disappears from the student API, with its seats, but nothing is deleted, and \
            each seat keeps its own status: reactivating the room brings it back as it was. A room can't be \
            deactivated while any of its seats has a confirmed or checked-in reservation that hasn't ended: \
            reservations are never cancelled automatically. Find them with GET /api/v1/admin/reservations \
            (roomId, status=CONFIRMED&status=CHECKED_IN, from=now).""")
    @ApiResponse(responseCode = "200", description = "The room with its new status and version", useReturnTypeSchema = true)
    @ApiResponse(responseCode = "400", description = "VALIDATION_FAILED, with fieldErrors; MALFORMED_REQUEST for a body "
            + "that isn't valid JSON, has a value of the wrong type or an unknown field",
            content = @Content(mediaType = APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(ref = ProblemSchema.REF)))
    @ApiResponse(responseCode = "404", description = "RESOURCE_NOT_FOUND: no room has this id",
            content = @Content(mediaType = APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(ref = ProblemSchema.REF)))
    @ApiResponse(responseCode = "409", description = "OPTIMISTIC_LOCK_CONFLICT: the room changed since `version` was read; "
            + "ROOM_HAS_ACTIVE_RESERVATIONS: a confirmed or checked-in reservation of one of its seats hasn't ended. "
            + "Nothing was changed.",
            content = @Content(mediaType = APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(ref = ProblemSchema.REF)))
    @PatchMapping("/{id}/status")
    AdminRoomDetailsResponse changeRoomStatus(@Parameter(description = "The room's id") @PathVariable long id,
            @Valid @RequestBody UpdateRoomStatusRequest request, CurrentUser admin) {
        return rooms.changeRoomStatus(id, request, admin);
    }

    @Operation(summary = "Add seats to a room", description = """
            Creates every seat in the list, in one transaction: all of them or none. New seats are in \
            service. Labels are stored upper-case and must be unique within the room, retired seats \
            included. Works for inactive rooms too, so a room can be set up before it opens.""")
    @ApiResponse(responseCode = "201", description = "The new seats, in the order of the request", useReturnTypeSchema = true)
    @ApiResponse(responseCode = "400", description = "VALIDATION_FAILED, with fieldErrors (including a label repeated "
            + "in the request); MALFORMED_REQUEST for a body that isn't valid JSON, has a value of the wrong type or an "
            + "unknown field",
            content = @Content(mediaType = APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(ref = ProblemSchema.REF)))
    @ApiResponse(responseCode = "404", description = "RESOURCE_NOT_FOUND: no room has this id",
            content = @Content(mediaType = APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(ref = ProblemSchema.REF)))
    @ApiResponse(responseCode = "409", description = "DUPLICATE_SEAT_LABEL: the room already has a seat with one of "
            + "the labels. No seat was created.",
            content = @Content(mediaType = APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(ref = ProblemSchema.REF)))
    @PostMapping("/{id}/seats")
    @ResponseStatus(HttpStatus.CREATED)
    List<AdminSeatResponse> addSeats(@Parameter(description = "The room's id") @PathVariable long id,
            @Valid @RequestBody CreateSeatsRequest request, CurrentUser admin) {
        return rooms.addSeats(id, request, admin);
    }
}

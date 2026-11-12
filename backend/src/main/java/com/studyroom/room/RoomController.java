package com.studyroom.room;

import static org.springframework.http.MediaType.APPLICATION_PROBLEM_JSON_VALUE;

import com.studyroom.common.web.PageResponse;
import com.studyroom.common.web.ProblemSchema;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Pattern;
import java.util.List;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Room browsing for every signed-in user, students and administrators alike: search the active
 * rooms, read one, list its seats. Read-only. Inactive rooms and retired seats never appear, and
 * nothing here says whether a seat is free at a given time: that's availability,
 * {@code GET /api/v1/rooms/{id}/availability}, in the {@code availability} module.
 *
 * <p>Parameters are checked before anything is queried. A value of the wrong type, such as
 * {@code floor=two} or {@code type=quiet}, gets 400 {@code INVALID_PARAMETER}. A value out of range,
 * or an unsupported sort, gets 400 {@code VALIDATION_FAILED} with {@code fieldErrors}. Unknown
 * parameters are ignored.
 */
@RestController
@RequestMapping("/api/v1/rooms")
@Tag(name = "Rooms", description = "Browsing the active rooms and their seats: any signed-in user")
@ApiResponse(responseCode = "401", description = "No access token, or an invalid one, or its account is disabled or deleted",
        content = @Content(mediaType = APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(ref = ProblemSchema.REF)))
class RoomController {

    static final String DEFAULT_PAGE_SIZE = "10";
    static final int MAX_PAGE_SIZE = 50;
    /**
     * The last page number a client may ask for. It keeps {@code OFFSET} bounded: at most 500,000
     * rows skipped, far more rooms than any library has.
     */
    static final int MAX_PAGE = 10_000;

    private final RoomBrowsingService rooms;

    RoomController(RoomBrowsingService rooms) {
        this.rooms = rooms;
    }

    @Operation(summary = "Search active rooms", description = """
            Active rooms only. Every filter given must hold (logical AND); PostgreSQL does the \
            filtering, sorting and paging. Results are sorted by one field, with ties broken by id, \
            so pages never overlap.""")
    @ApiResponse(responseCode = "200", description = "One page of rooms; empty content past the last page",
            useReturnTypeSchema = true)
    @ApiResponse(responseCode = "400", description = "INVALID_PARAMETER for a value of the wrong type; "
            + "VALIDATION_FAILED, with fieldErrors, for a value out of range or an unsupported sort",
            content = @Content(mediaType = APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(ref = ProblemSchema.REF)))
    @GetMapping
    PageResponse<RoomSummaryResponse> searchRooms(
            @Parameter(description = "Exact floor number")
            @RequestParam(required = false) @Min(Short.MIN_VALUE) @Max(Short.MAX_VALUE) Integer floor,
            @Parameter(description = "Room type")
            @RequestParam(required = false) RoomType type,
            @Parameter(description = "An amenity the room must have. Repeat the parameter to require several, "
                    + "all of them: amenity=WHITEBOARD&amenity=PROJECTOR")
            @RequestParam(name = "amenity", required = false) List<Amenity> amenities,
            @Parameter(description = "Minimum number of active seats (the room's capacity), not of seats free "
                    + "at a particular time")
            @RequestParam(required = false) @Min(0) Integer minSeats,
            @Parameter(description = "Page number, from 0")
            @RequestParam(defaultValue = "0") @Min(0) @Max(MAX_PAGE) int page,
            @Parameter(description = "Rooms per page")
            @RequestParam(defaultValue = DEFAULT_PAGE_SIZE) @Min(1) @Max(MAX_PAGE_SIZE) int size,
            @Parameter(description = "name, code, floor or type, optionally followed by ,asc (the default) or ,desc")
            @RequestParam(defaultValue = RoomSort.DEFAULT)
            @Pattern(regexp = RoomSort.PATTERN, message = RoomSort.INVALID_MESSAGE) String sort) {
        RoomSearchCriteria criteria = RoomSearchCriteria.of(floor, type, amenities, minSeats);
        return PageResponse.of(rooms.search(criteria, page, size, RoomSort.parse(sort)));
    }

    @Operation(summary = "Get an active room")
    @ApiResponse(responseCode = "200", description = "The room, with its seat counts", useReturnTypeSchema = true)
    @ApiResponse(responseCode = "400", description = "INVALID_PARAMETER: the id isn't an integer",
            content = @Content(mediaType = APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(ref = ProblemSchema.REF)))
    @ApiResponse(responseCode = "404", description = "RESOURCE_NOT_FOUND, for an unknown room and an inactive one alike",
            content = @Content(mediaType = APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(ref = ProblemSchema.REF)))
    @GetMapping("/{id}")
    RoomDetailsResponse getRoom(@Parameter(description = "The room's id") @PathVariable long id) {
        return rooms.getRoom(id);
    }

    @Operation(summary = "List the active seats of an active room", description = """
            Seats in service only, ordered by label as people read them (A2 before A10). Says nothing \
            about whether a seat is free at a particular time.""")
    @ApiResponse(responseCode = "200", description = "The room's active seats; an empty list if it has none",
            useReturnTypeSchema = true)
    @ApiResponse(responseCode = "400", description = "INVALID_PARAMETER: the id isn't an integer",
            content = @Content(mediaType = APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(ref = ProblemSchema.REF)))
    @ApiResponse(responseCode = "404", description = "RESOURCE_NOT_FOUND, for an unknown room and an inactive one alike",
            content = @Content(mediaType = APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(ref = ProblemSchema.REF)))
    @GetMapping("/{id}/seats")
    List<SeatResponse> getRoomSeats(@Parameter(description = "The room's id") @PathVariable long id) {
        return rooms.getActiveSeats(id);
    }
}

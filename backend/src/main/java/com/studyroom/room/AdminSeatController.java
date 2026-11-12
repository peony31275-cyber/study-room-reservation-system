package com.studyroom.room;

import static org.springframework.http.MediaType.APPLICATION_PROBLEM_JSON_VALUE;

import com.studyroom.common.web.ProblemSchema;
import com.studyroom.security.CurrentUser;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Seat management for administrators: relabel a seat, change its features, retire it or put it back
 * in service. Seats are created through their room ({@code POST /api/v1/admin/rooms/{id}/seats}),
 * listed with it ({@code GET /api/v1/admin/rooms/{id}}), never deleted, and never moved to another
 * room.
 */
@RestController
@RequestMapping("/api/v1/admin/seats")
@Tag(name = AdminRoomController.TAG)
@ApiResponse(responseCode = "401", description = "No access token, or an invalid one, or its account is disabled or deleted",
        content = @Content(mediaType = APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(ref = ProblemSchema.REF)))
@ApiResponse(responseCode = "403", description = "ACCESS_DENIED: the account isn't an administrator",
        content = @Content(mediaType = APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(ref = ProblemSchema.REF)))
class AdminSeatController {

    private final RoomAdministrationService rooms;

    AdminSeatController(RoomAdministrationService rooms) {
        this.rooms = rooms;
    }

    @Operation(summary = "Change a seat", description = """
            A partial update: fields left out keep their values, and `version` must be the seat's current \
            version. `active` false retires the seat, true puts it back in service; a seat can't be retired \
            while it has a confirmed or checked-in reservation that hasn't ended. The label must stay \
            unique within the room. A seat can't move to another room: retire it and create a new one \
            there. A change increments the version; a request that changes nothing keeps it.""")
    @ApiResponse(responseCode = "200", description = "The seat as changed, with its new version", useReturnTypeSchema = true)
    @ApiResponse(responseCode = "400", description = "VALIDATION_FAILED, with fieldErrors (also for a roomId, which "
            + "can't change); MALFORMED_REQUEST for a body that isn't valid JSON, has a value of the wrong type or an "
            + "unknown field",
            content = @Content(mediaType = APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(ref = ProblemSchema.REF)))
    @ApiResponse(responseCode = "404", description = "RESOURCE_NOT_FOUND: no seat has this id",
            content = @Content(mediaType = APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(ref = ProblemSchema.REF)))
    @ApiResponse(responseCode = "409", description = "OPTIMISTIC_LOCK_CONFLICT: the seat changed since `version` was read; "
            + "DUPLICATE_SEAT_LABEL: another seat of the room has the new label; SEAT_HAS_ACTIVE_RESERVATIONS: retiring it "
            + "while a confirmed or checked-in reservation of it hasn't ended. Nothing was changed.",
            content = @Content(mediaType = APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(ref = ProblemSchema.REF)))
    @PatchMapping("/{id}")
    AdminSeatResponse updateSeat(@Parameter(description = "The seat's id") @PathVariable long id,
            @Valid @RequestBody UpdateSeatRequest request, CurrentUser admin) {
        return rooms.updateSeat(id, request, admin);
    }
}

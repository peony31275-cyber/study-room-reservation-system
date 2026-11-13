package com.studyroom.reservation;

import com.studyroom.user.UserSummary;
import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Instant;

/**
 * A reservation as administrators see it: everything its owner sees, plus who the owner is, who
 * cancelled it, and when it last changed. Built field by field; the owner's account appears with
 * its id, name and email only, read with a projection ({@link UserSummary}), so nothing secret is
 * even loaded. A change the lifecycle job made shows in {@code updatedAt} and {@code version}.
 */
record AdminReservationResponse(
        long id,
        ReservationStatus status,
        @Schema(description = "The first instant of the reservation (UTC)") Instant startTime,
        @Schema(description = "The end of the reservation, excluded (UTC)") Instant endTime,
        ReservedRoom room,
        ReservedSeat seat,
        ReservationOwner owner,
        Instant createdAt,
        @Schema(description = "When it last changed") Instant updatedAt,
        @Schema(description = "When its owner checked in; null unless CHECKED_IN or COMPLETED", nullable = true)
        Instant checkedInAt,
        @Schema(description = "When it was cancelled; null unless CANCELLED", nullable = true) Instant cancelledAt,
        @Schema(description = "The account that cancelled it, its owner or an administrator; null unless CANCELLED",
                nullable = true) Long cancelledByUserId,
        @Schema(description = "The reason given when it was cancelled, if any", nullable = true) String cancellationReason,
        @Schema(description = "How many times it has changed: 0 when booked, one more with each change", example = "1")
        long version) {

    /**
     * From a reservation whose seat and room are loaded (fetched with it), and its owner's summary.
     * After a change, flush first: the version and the update time are the ones the flush wrote.
     *
     * @param owner {@code null} only if the owner's account is gone, which the foreign key prevents
     */
    static AdminReservationResponse of(Reservation reservation, UserSummary owner) {
        return new AdminReservationResponse(reservation.getId(), reservation.getStatus(), reservation.getStartTime(),
                reservation.getEndTime(), ReservedRoom.of(reservation.getSeat().getRoom()),
                ReservedSeat.of(reservation.getSeat()), ReservationOwner.of(reservation.getUserId(), owner),
                reservation.getCreatedAt(), reservation.getUpdatedAt(), reservation.getCheckedInAt(),
                reservation.getCancelledAt(), reservation.getCancelledById(), reservation.getCancellationReason(),
                reservation.getVersion());
    }

    /** The account a reservation belongs to: the fields an administrator needs to identify or reach it. */
    record ReservationOwner(long id, String fullName, String email) {

        static ReservationOwner of(long userId, UserSummary owner) {
            return owner == null ? new ReservationOwner(userId, null, null)
                    : new ReservationOwner(owner.id(), owner.fullName(), owner.email());
        }
    }
}

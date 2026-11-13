package com.studyroom.reservation;

import com.studyroom.room.BookableSeat;
import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Instant;

/**
 * A reservation as its owner sees it, built field by field from the entity: its interval and
 * status, the room and seat, what happened to it, and its version. Nothing about other accounts: who
 * cancelled it is only "you" or "an administrator".
 *
 * <p>Times are UTC instants. The library's opening hours and slot grid are in its own time zone,
 * which clients convert to for display.
 */
record ReservationResponse(
        long id,
        ReservationStatus status,
        @Schema(description = "The first instant of the reservation (UTC)", example = "2026-11-20T18:00:00Z") Instant startTime,
        @Schema(description = "The end of the reservation, excluded (UTC)", example = "2026-11-20T20:00:00Z") Instant endTime,
        ReservedRoom room,
        ReservedSeat seat,
        @Schema(description = "When it was booked") Instant createdAt,
        @Schema(description = "When its owner checked in; null unless CHECKED_IN or COMPLETED", nullable = true)
        Instant checkedInAt,
        @Schema(description = "When it was cancelled; null unless CANCELLED", nullable = true) Instant cancelledAt,
        @Schema(description = "Who cancelled it: its owner, or an administrator; null unless CANCELLED", nullable = true)
        CancelledBy cancelledBy,
        @Schema(description = "The reason an administrator gave when cancelling it, if any", nullable = true)
        String cancellationReason,
        @Schema(description = "How many times it has changed: 0 when booked, one more with each change (a check-in, a "
                + "cancellation, a completion, a no-show). Of two copies, the one with the higher version is newer.",
                example = "1") long version) {

    /** Who cancelled a reservation, as its owner may know it. */
    enum CancelledBy {
        OWNER,
        ADMINISTRATOR
    }

    /**
     * From a reservation whose seat and room are loaded (fetched with it). After a change, flush
     * first: the version is the one the flush wrote.
     */
    static ReservationResponse of(Reservation reservation) {
        return new ReservationResponse(reservation.getId(), reservation.getStatus(), reservation.getStartTime(),
                reservation.getEndTime(), ReservedRoom.of(reservation.getSeat().getRoom()),
                ReservedSeat.of(reservation.getSeat()), reservation.getCreatedAt(), reservation.getCheckedInAt(),
                reservation.getCancelledAt(), cancelledBy(reservation), reservation.getCancellationReason(),
                reservation.getVersion());
    }

    /** From a reservation just booked, with the seat and room its booking locked. */
    static ReservationResponse of(Reservation reservation, BookableSeat seat) {
        return new ReservationResponse(reservation.getId(), reservation.getStatus(), reservation.getStartTime(),
                reservation.getEndTime(), ReservedRoom.of(seat), ReservedSeat.of(seat), reservation.getCreatedAt(),
                reservation.getCheckedInAt(), reservation.getCancelledAt(), cancelledBy(reservation),
                reservation.getCancellationReason(), reservation.getVersion());
    }

    /** Read from the foreign keys alone: the canceller's account isn't loaded. */
    private static CancelledBy cancelledBy(Reservation reservation) {
        Long cancelledById = reservation.getCancelledById();
        if (cancelledById == null) {
            return null;
        }
        return cancelledById.equals(reservation.getUserId()) ? CancelledBy.OWNER : CancelledBy.ADMINISTRATOR;
    }
}

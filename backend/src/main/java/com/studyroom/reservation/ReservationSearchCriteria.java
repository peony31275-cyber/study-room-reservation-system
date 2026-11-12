package com.studyroom.reservation;

import com.studyroom.common.error.BusinessRuleViolationException;
import com.studyroom.common.error.ErrorCode;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Collection;
import java.util.EnumSet;
import java.util.Objects;
import java.util.Set;

/**
 * The filters of a reservation list. Each is optional, and those given must all hold.
 *
 * @param userId   the owner's account, or {@code null} for any owner. A student's own list always
 *                 sets it, to the caller.
 * @param roomId   reservations of the room's seats, or {@code null} for any room
 * @param seatId   reservations of the seat, or {@code null} for any seat
 * @param statuses the statuses to include; empty for every status
 * @param from     only reservations that end after this instant, or {@code null}
 * @param to       only reservations that start before this instant, or {@code null}. With
 *                 {@code from}, the reservations that overlap the half-open window [from, to).
 */
record ReservationSearchCriteria(Long userId, Long roomId, Long seatId, Set<ReservationStatus> statuses, Instant from,
        Instant to) {

    ReservationSearchCriteria {
        statuses = statuses == null || statuses.isEmpty()
                ? Set.of()
                : Set.copyOf(statuses);
    }

    /**
     * Criteria from request parameters, where any filter may be missing and the status list may hold
     * duplicates, or the {@code null} an empty parameter converts to.
     *
     * @throws BusinessRuleViolationException ({@code INVALID_TIME_RANGE}) if {@code to} isn't after
     *         {@code from}
     */
    static ReservationSearchCriteria of(Long userId, Long roomId, Long seatId, Collection<ReservationStatus> statuses,
            OffsetDateTime from, OffsetDateTime to) {
        if (from != null && to != null && !to.isAfter(from)) {
            throw new BusinessRuleViolationException(ErrorCode.INVALID_TIME_RANGE, "'to' must be after 'from'.");
        }
        EnumSet<ReservationStatus> selected = EnumSet.noneOf(ReservationStatus.class);
        if (statuses != null) {
            statuses.stream().filter(Objects::nonNull).forEach(selected::add);
        }
        return new ReservationSearchCriteria(userId, roomId, seatId, selected,
                from == null ? null : from.toInstant(), to == null ? null : to.toInstant());
    }

    /** The same filters, restricted to one owner's reservations. */
    ReservationSearchCriteria ownedBy(long ownerId) {
        return new ReservationSearchCriteria(ownerId, roomId, seatId, statuses, from, to);
    }
}

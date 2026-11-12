package com.studyroom.reservation;

import com.studyroom.room.Seat;
import jakarta.persistence.criteria.CriteriaQuery;
import jakarta.persistence.criteria.Fetch;
import jakarta.persistence.criteria.Root;
import jakarta.persistence.criteria.Subquery;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.springframework.data.jpa.domain.Specification;

/**
 * Reservation list filters as JPA Criteria predicates, so PostgreSQL does the filtering, counting
 * and paging.
 *
 * <p><strong>One query per page, however many reservations it holds.</strong> The page query
 * fetches each reservation's seat and the seat's room with inner joins: to-one associations, so
 * each reservation stays one row and the database pages correctly. The count query fetches
 * nothing. Owners are never fetched here: administrators' listings read them afterwards, for the
 * whole page in one query, without loading any account entity.
 *
 * <p>The owner filter compares the {@code user_id} foreign key directly; the room filter is a
 * subquery on the room's seats, so neither adds a join of its own to the outer query.
 */
final class ReservationSpecifications {

    private ReservationSpecifications() {
    }

    /** Reservations matching every given filter, with their seats and rooms fetched. */
    static Specification<Reservation> matching(ReservationSearchCriteria criteria) {
        List<Specification<Reservation>> filters = new ArrayList<>();
        filters.add(fetchingSeatAndRoom());
        if (criteria.userId() != null) {
            filters.add(ownedBy(criteria.userId()));
        }
        if (criteria.seatId() != null) {
            filters.add(onSeat(criteria.seatId()));
        }
        if (criteria.roomId() != null) {
            filters.add(inRoom(criteria.roomId()));
        }
        if (!criteria.statuses().isEmpty()) {
            filters.add(withStatusIn(criteria.statuses()));
        }
        if (criteria.from() != null) {
            filters.add(endingAfter(criteria.from()));
        }
        if (criteria.to() != null) {
            filters.add(startingBefore(criteria.to()));
        }
        return Specification.allOf(filters);
    }

    /** No condition: fetches the seat and its room, in the page query only. */
    static Specification<Reservation> fetchingSeatAndRoom() {
        return (reservation, query, cb) -> {
            if (query != null && !isCountQuery(query)) {
                Fetch<Reservation, Seat> seat = reservation.fetch("seat");
                seat.fetch("room");
            }
            return null;
        };
    }

    static Specification<Reservation> ownedBy(long userId) {
        return (reservation, query, cb) -> cb.equal(reservation.get("user").get("id"), userId);
    }

    static Specification<Reservation> onSeat(long seatId) {
        return (reservation, query, cb) -> cb.equal(reservation.get("seat").get("id"), seatId);
    }

    /** {@code seat_id IN (SELECT id FROM seat WHERE room_id = ?)}. */
    static Specification<Reservation> inRoom(long roomId) {
        return (reservation, query, cb) -> {
            Subquery<Long> seatsOfRoom = query.subquery(Long.class);
            Root<Seat> seat = seatsOfRoom.from(Seat.class);
            seatsOfRoom.select(seat.get("id")).where(cb.equal(seat.get("room").get("id"), roomId));
            return reservation.get("seat").get("id").in(seatsOfRoom);
        };
    }

    static Specification<Reservation> withStatusIn(Set<ReservationStatus> statuses) {
        return (reservation, query, cb) -> reservation.get("status").in(statuses);
    }

    /** Ends after the instant: with half-open intervals, it's still under way at it, or later. */
    static Specification<Reservation> endingAfter(Instant from) {
        return (reservation, query, cb) -> cb.greaterThan(reservation.get("endTime"), from);
    }

    static Specification<Reservation> startingBefore(Instant to) {
        return (reservation, query, cb) -> cb.lessThan(reservation.get("startTime"), to);
    }

    /** Spring Data builds the count query as a {@code CriteriaQuery<Long>}; a page query is never one. */
    private static boolean isCountQuery(CriteriaQuery<?> query) {
        return Long.class.equals(query.getResultType()) || long.class.equals(query.getResultType());
    }
}

package com.studyroom.room;

import jakarta.persistence.criteria.Join;
import jakarta.persistence.criteria.Root;
import jakarta.persistence.criteria.Subquery;
import java.util.ArrayList;
import java.util.List;
import org.springframework.data.jpa.domain.Specification;

/**
 * Room search filters as JPA Criteria predicates, so PostgreSQL does all the filtering, counting
 * and paging.
 *
 * <p>No filter joins another table into the outer query. Amenities and seat counts are checked in
 * correlated subqueries, so each room is one row of the result however many amenities or seats it
 * has: no duplicates on a page, and an exact {@code COUNT} for the totals.
 */
final class RoomSpecifications {

    private RoomSpecifications() {
    }

    /** Active rooms matching every given filter: what students and the browsing API see. */
    static Specification<Room> matching(RoomSearchCriteria criteria) {
        List<Specification<Room>> filters = new ArrayList<>();
        filters.add(isActive());
        filters.addAll(filtersOf(criteria));
        return Specification.allOf(filters);
    }

    /**
     * Rooms of any status matching every given filter: what administrators see.
     *
     * @param active only active rooms if {@code true}, only inactive ones if {@code false}, both if
     *               {@code null}
     */
    static Specification<Room> matchingAnyStatus(RoomSearchCriteria criteria, Boolean active) {
        List<Specification<Room>> filters = new ArrayList<>();
        if (active != null) {
            filters.add(active ? isActive() : isInactive());
        }
        filters.addAll(filtersOf(criteria));
        return Specification.allOf(filters);
    }

    private static List<Specification<Room>> filtersOf(RoomSearchCriteria criteria) {
        List<Specification<Room>> filters = new ArrayList<>();
        if (criteria.floor() != null) {
            filters.add(onFloor(criteria.floor()));
        }
        if (criteria.type() != null) {
            filters.add(ofType(criteria.type()));
        }
        for (Amenity amenity : criteria.amenities()) {
            filters.add(hasAmenity(amenity));
        }
        if (criteria.minSeats() != null && criteria.minSeats() > 0) {
            filters.add(hasAtLeastActiveSeats(criteria.minSeats()));
        }
        return filters;
    }

    static Specification<Room> isActive() {
        return (room, query, cb) -> cb.isTrue(room.get("active"));
    }

    static Specification<Room> isInactive() {
        return (room, query, cb) -> cb.isFalse(room.get("active"));
    }

    static Specification<Room> onFloor(int floor) {
        // The column is a SMALLINT, and the attribute a short: compare with a short.
        short value = (short) floor;
        return (room, query, cb) -> cb.equal(room.get("floor"), value);
    }

    static Specification<Room> ofType(RoomType type) {
        return (room, query, cb) -> cb.equal(room.get("type"), type);
    }

    /** {@code EXISTS (SELECT ... FROM room_amenity WHERE room_id = room.id AND amenity = ?)}. */
    static Specification<Room> hasAmenity(Amenity amenity) {
        return (room, query, cb) -> {
            Subquery<Amenity> match = query.subquery(Amenity.class);
            Root<Room> sameRoom = match.correlate(room);
            Join<Room, Amenity> amenities = sameRoom.join("amenities");
            return cb.exists(match.select(amenities).where(cb.equal(amenities, amenity)));
        };
    }

    /** {@code (SELECT count(...) FROM seat WHERE room_id = room.id AND active) >= ?}. */
    static Specification<Room> hasAtLeastActiveSeats(int minimum) {
        return (room, query, cb) -> {
            Subquery<Long> activeSeats = query.subquery(Long.class);
            Root<Seat> seat = activeSeats.from(Seat.class);
            activeSeats.select(cb.count(seat)).where(cb.equal(seat.get("room"), room), cb.isTrue(seat.get("active")));
            return cb.greaterThanOrEqualTo(activeSeats, (long) minimum);
        };
    }
}

package com.studyroom.room;

import java.util.Collection;
import java.util.Set;

/**
 * The filters of a room search. Each is optional, and those given must all hold (logical AND).
 * Whatever the filters, only active rooms are found.
 *
 * @param floor     the exact floor, or {@code null} for any floor
 * @param type      the room type, or {@code null} for any type
 * @param amenities amenities a room must all have; empty for no amenity filter
 * @param minSeats  the minimum number of active seats, or {@code null} for no minimum. It counts
 *                  seats that exist and are in service, not seats that are free at some time.
 */
record RoomSearchCriteria(Integer floor, RoomType type, Set<Amenity> amenities, Integer minSeats) {

    /** No filter at all: every active room. */
    static final RoomSearchCriteria ANY = new RoomSearchCriteria(null, null, Set.of(), null);

    RoomSearchCriteria {
        if (floor != null && (floor < Short.MIN_VALUE || floor > Short.MAX_VALUE)) {
            throw new IllegalArgumentException("floor out of range: " + floor);
        }
        if (minSeats != null && minSeats < 0) {
            throw new IllegalArgumentException("minSeats must not be negative: " + minSeats);
        }
        amenities = AmenitySets.copyOf(amenities);
    }

    /**
     * Criteria from request parameters, where any filter may be missing and the amenity list may
     * contain duplicates or the {@code null} an empty parameter converts to.
     */
    static RoomSearchCriteria of(Integer floor, RoomType type, Collection<Amenity> amenities, Integer minSeats) {
        return new RoomSearchCriteria(floor, type, AmenitySets.copyOf(amenities), minSeats);
    }
}

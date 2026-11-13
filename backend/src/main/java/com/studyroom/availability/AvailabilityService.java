package com.studyroom.availability;

import com.studyroom.common.error.ResourceNotFoundException;
import com.studyroom.reservation.BookingPolicy;
import java.time.Clock;
import java.time.Instant;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

/**
 * Which seats of a room are free for an interval: from PostgreSQL ({@link AvailabilityQuery}), or,
 * when {@code studyroom.cache.enabled} is true, through the Redis cache ({@link AvailabilityCache}),
 * which asks PostgreSQL on a miss.
 *
 * <p><strong>The interval must be bookable</strong>, by the same rules as a booking
 * ({@link BookingPolicy}): on the slot grid, not too long, not in the past, within the horizon, and
 * within the room's opening hours. So a seat listed as free is one the caller could book for exactly
 * that interval right now, quota permitting. <strong>Every request is checked, hit or miss:</strong>
 * the interval's rules before the cache is asked (an interval that has passed, or gone beyond the
 * horizon, is refused before any answer is looked up), and the opening hours on whatever answer comes
 * back, the cache's included, against the hours it was computed with. A refused request caches
 * nothing.
 *
 * <p><strong>Not transactional itself:</strong> an answer from the cache needs no database
 * connection at all. A miss, and every request while caching is off, runs the query's own read-only
 * transaction.
 *
 * <p><strong>Informational only.</strong> By the time a booking arrives, a listed seat may be taken,
 * or, for at most the cache's TTL after a lost invalidation, a seat listed as taken may be free. The
 * booking's exclusion constraints decide; the cache is never asked.
 */
@Service
class AvailabilityService {

    private final AvailabilityQuery database;
    /** {@code null} while caching is off. */
    private final AvailabilityCache cache;
    private final BookingPolicy policy;
    private final Clock clock;

    AvailabilityService(AvailabilityQuery database, ObjectProvider<AvailabilityCache> cache, BookingPolicy policy,
            Clock clock) {
        this.database = database;
        this.cache = cache.getIfAvailable();
        this.policy = policy;
        this.clock = clock;
    }

    /**
     * The room's seats that are free for the half-open interval [{@code start}, {@code end}).
     *
     * @throws ResourceNotFoundException if no active room has this id (an inactive room answers
     *         exactly like an unknown one)
     * @throws com.studyroom.common.error.BusinessRuleViolationException if the interval breaks a
     *         booking rule
     */
    public RoomAvailabilityResponse findAvailableSeats(long roomId, Instant start, Instant end) {
        policy.checkInterval(start, end, clock.instant());
        if (cache == null) {
            return database.find(roomId, start, end).response();
        }
        Availability availability = cache.find(roomId, start, end, () -> database.find(roomId, start, end));
        policy.checkOpeningHours(start, end, availability.opensAt(), availability.closesAt());
        return availability.response();
    }

    /** Whether answers go through the cache. */
    boolean isCaching() {
        return cache != null;
    }
}

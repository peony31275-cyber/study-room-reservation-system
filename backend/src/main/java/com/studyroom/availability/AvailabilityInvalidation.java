package com.studyroom.availability;

import com.studyroom.common.persistence.AfterConnectionRelease;
import com.studyroom.reservation.SeatOccupancyChanged;
import com.studyroom.room.RoomChanged;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.util.Collection;
import java.util.Locale;
import java.util.Set;
import org.springframework.transaction.event.TransactionalEventListener;

/**
 * Invalidates the availability cache whenever what's free in a room may have changed, once the
 * change is committed: a booking, a cancellation, a no-show or completion recorded by the lifecycle
 * job ({@link SeatOccupancyChanged}), and any change to a room or its seats ({@link RoomChanged}).
 * Only when {@code studyroom.cache.enabled} is true; otherwise nobody listens, and the events cost
 * nothing.
 *
 * <p><strong>After the commit, never before, never instead.</strong> Each listener runs in the
 * transaction's {@code AFTER_COMMIT} phase: a change that's refused or rolled back invalidates
 * nothing, and one that commits invalidates on the thread that committed it, before its request is
 * answered, so the client that made a change, and anyone it tells, then reads the new state on any
 * instance. (An event published outside a transaction, which none is, would be acted on at once.)
 * Redis being unavailable never fails the change, which has committed already: the invalidation is
 * deferred ({@link AvailabilityCache#invalidate}).
 *
 * <p><strong>After the connection is back in the pool.</strong> Spring runs this phase while the
 * transaction still holds its database connection, so the Redis round trip is handed to
 * {@link AfterConnectionRelease}: it runs once the connection is released, still on the committing
 * thread and still before the change's request is answered. A slow Redis then slows the requests that
 * change something, by at most the Redis command timeout, but never holds a database connection
 * meanwhile (Step 17 measured why: {@code docs/performance/redis-benchmark.md}). Its duration is timed
 * as {@value #AFTER_COMMIT_METRIC}.
 */
final class AvailabilityInvalidation {

    /** The after-commit invalidations: how long each took, its transaction's connection already released. */
    static final String AFTER_COMMIT_METRIC = "studyroom.cache.availability.after-commit";

    private final AvailabilityCache cache;
    private final Timer afterCommit;

    AvailabilityInvalidation(AvailabilityCache cache, MeterRegistry meters) {
        this.cache = cache;
        this.afterCommit = Timer.builder(AFTER_COMMIT_METRIC)
                .description("After-commit invalidations of the availability cache, run once the transaction's connection is released")
                .register(meters);
    }

    @TransactionalEventListener(fallbackExecution = true)
    void onSeatOccupancyChanged(SeatOccupancyChanged change) {
        invalidate(change.roomIds(), change.cause().name().toLowerCase(Locale.ROOT).replace('_', '-'));
    }

    @TransactionalEventListener(fallbackExecution = true)
    void onRoomChanged(RoomChanged change) {
        invalidate(Set.of(change.roomId()), change.scope() == RoomChanged.Scope.ROOM ? "room" : "seat");
    }

    private void invalidate(Collection<Long> roomIds, String cause) {
        AfterConnectionRelease.run(() -> afterCommit.record(() -> cache.invalidate(roomIds, cause)));
    }
}

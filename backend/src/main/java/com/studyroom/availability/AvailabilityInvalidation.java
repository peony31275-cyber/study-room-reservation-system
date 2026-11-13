package com.studyroom.availability;

import com.studyroom.reservation.SeatOccupancyChanged;
import com.studyroom.room.RoomChanged;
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
 * <p>The phase runs while the transaction's connection is still held, so it must stay short: one
 * {@code SET} per room, bounded by the Redis command timeout, and skipped at once while the circuit
 * breaker is open.
 */
final class AvailabilityInvalidation {

    private final AvailabilityCache cache;

    AvailabilityInvalidation(AvailabilityCache cache) {
        this.cache = cache;
    }

    @TransactionalEventListener(fallbackExecution = true)
    void onSeatOccupancyChanged(SeatOccupancyChanged change) {
        cache.invalidate(change.roomIds(), change.cause().name().toLowerCase(Locale.ROOT).replace('_', '-'));
    }

    @TransactionalEventListener(fallbackExecution = true)
    void onRoomChanged(RoomChanged change) {
        cache.invalidate(Set.of(change.roomId()), change.scope() == RoomChanged.Scope.ROOM ? "room" : "seat");
    }
}

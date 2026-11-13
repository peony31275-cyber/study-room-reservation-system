package com.studyroom.room;

import java.util.Objects;

/**
 * Announces a change to a room, or to its seats, that what's free in the room can depend on: the
 * room's details (code, name, opening hours and the rest), its activation or deactivation, new
 * seats, or a seat's label, features or status. {@link RoomAdministrationService} publishes it inside
 * the change's transaction, after its write, for every change it makes to an existing room; a
 * listener that must act only once the change is committed listens with
 * {@code @TransactionalEventListener}, as the availability cache does. A new room needs none: nothing
 * can have been cached about an id that didn't exist.
 *
 * <p>The room module doesn't know who listens, or whether anyone does.
 *
 * @param roomId the room that changed, or whose seats did
 * @param scope  what changed
 */
public record RoomChanged(long roomId, Scope scope) {

    public RoomChanged {
        Objects.requireNonNull(scope, "scope");
    }

    /** What changed. */
    public enum Scope {

        /** The room itself: its details, or its status. */
        ROOM,

        /** Its seats: new ones, or a seat's label, features or status. */
        SEATS
    }
}

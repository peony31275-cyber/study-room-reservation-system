package com.studyroom.reservation;

import java.util.Collections;
import java.util.EnumSet;
import java.util.Set;

/**
 * The status of a {@link Reservation}, stored by name. The database accepts exactly these names
 * ({@code reservation_status_valid}), and only the changes {@link #canChangeTo} allows (trigger
 * {@code reservation_status_transition_allowed}).
 *
 * <pre>
 * CONFIRMED ──check-in──▶ CHECKED_IN ──the reservation ends──▶ COMPLETED
 *     │
 *     ├──cancellation──▶ CANCELLED
 *     │
 *     └──no check-in in time──▶ NO_SHOW
 * </pre>
 *
 * <p>Only {@linkplain #isActive() active} reservations, {@code CONFIRMED} and {@code CHECKED_IN},
 * occupy their interval: the exclusion constraints {@code reservation_seat_no_overlap} and
 * {@code reservation_user_no_overlap} cover them alone. The other three statuses are final.
 *
 * <p>The names are stored data: renaming one needs a migration of every row that holds it.
 */
public enum ReservationStatus {

    /**
     * Reserved and not checked in: the reservation is upcoming, or it has begun without a check-in
     * yet. It blocks its seat, and its owner's time, for its whole interval.
     */
    CONFIRMED,

    /** Its owner checked in and is using the seat. It keeps blocking until it's completed. */
    CHECKED_IN,

    /** A checked-in reservation that has ended. History: it blocks nothing. */
    COMPLETED,

    /**
     * Cancelled before check-in, by its owner or an administrator. History: its interval is free
     * again at once.
     */
    CANCELLED,

    /**
     * Not checked in in time. History: what's left of its interval is free again at once, for
     * anyone, its former owner included.
     */
    NO_SHOW;

    /**
     * {@code CONFIRMED} and {@code CHECKED_IN}: exactly the statuses that the exclusion constraints'
     * {@code WHERE} clause names. Unmodifiable.
     */
    public static final Set<ReservationStatus> ACTIVE = Collections.unmodifiableSet(EnumSet.of(CONFIRMED, CHECKED_IN));

    /** Whether a reservation with this status occupies its interval, blocking conflicting ones. */
    public boolean isActive() {
        return this == CONFIRMED || this == CHECKED_IN;
    }

    /**
     * Whether the lifecycle lets a reservation change from this status to {@code next}. A status
     * never changes to itself, and the final ones change to nothing.
     */
    public boolean canChangeTo(ReservationStatus next) {
        return switch (this) {
            case CONFIRMED -> next == CHECKED_IN || next == CANCELLED || next == NO_SHOW;
            case CHECKED_IN -> next == COMPLETED;
            case COMPLETED, CANCELLED, NO_SHOW -> false;
        };
    }
}

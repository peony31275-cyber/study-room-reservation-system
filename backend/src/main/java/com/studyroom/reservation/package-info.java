/**
 * Seat reservations and their lifecycle: booking, cancellation, check-in, automatic no-show
 * detection and completion.
 *
 * <p>Booking correctness is guaranteed by PostgreSQL (exclusion constraints and row locks), never
 * by application-level checks or by the availability cache.
 *
 * <p>Status: the persistence foundation is implemented (Phase 2, Step 12): the {@code reservation}
 * table and its constraints (migration {@code V3__create_reservation.sql}), the
 * {@link com.studyroom.reservation.Reservation} entity, {@link com.studyroom.reservation.ReservationStatus}
 * and its lifecycle, and the package-private repository. Booking, cancellation, check-in and the
 * scheduled status changes follow in later steps (see {@code docs/architecture.md}).
 */
package com.studyroom.reservation;

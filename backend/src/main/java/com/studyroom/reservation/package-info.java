/**
 * Seat reservations and their lifecycle: booking, cancellation, check-in, automatic no-show
 * detection and completion.
 *
 * <p>Booking correctness is guaranteed by PostgreSQL (exclusion constraints and row locks), never
 * by application-level checks or by the availability cache.
 *
 * <p>Status: planned for Phases 2–3 (see {@code docs/architecture.md}).
 */
package com.studyroom.reservation;

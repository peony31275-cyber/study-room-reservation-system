/**
 * Seat reservations and their lifecycle: booking, cancellation, the owner's reservations,
 * administrators' search and cancellation; later, check-in, automatic no-show detection and
 * completion.
 *
 * <p>Booking correctness is guaranteed by PostgreSQL (exclusion constraints, with row locks that make
 * conflicting bookings queue), never by application-level checks or by the availability cache.
 *
 * <p>Status:
 * <ul>
 *   <li><strong>Persistence foundation (Phase 2, Step 12):</strong> the {@code reservation} table and
 *       its constraints (migration {@code V3__create_reservation.sql}), the
 *       {@link com.studyroom.reservation.Reservation} entity,
 *       {@link com.studyroom.reservation.ReservationStatus} and its lifecycle, and the package-private
 *       repository.</li>
 *   <li><strong>Booking API (Step 13):</strong> {@code POST /api/v1/reservations} through
 *       {@link com.studyroom.reservation.BookingService}, which retries
 *       {@link com.studyroom.reservation.BookingAttempt}, one transaction that locks the student, the
 *       room and the seat in that order, checks the {@link com.studyroom.reservation.BookingPolicy}
 *       and inserts; the owner's list, details and cancellation
 *       ({@link com.studyroom.reservation.ReservationService}); administrators' search and
 *       cancellation ({@link com.studyroom.reservation.ReservationAdministrationService}); the room
 *       module's deactivation check ({@link com.studyroom.reservation.ActiveReservationsQuery}); and
 *       the availability module's view of taken seats ({@link com.studyroom.reservation.SeatOccupancy}).</li>
 *   <li><strong>Load hardening (Step 14):</strong> bounded lock waits, transient-failure retries, and
 *       the larger concurrency suite.</li>
 *   <li><strong>Check-in and the lifecycle (Step 15):</strong> the owner's check-in, and
 *       {@link com.studyroom.reservation.ReservationLifecycle}, the scheduled job that records no-shows
 *       and completions.</li>
 *   <li><strong>Announcements (Step 16):</strong> every committed change of what's taken is announced
 *       as {@link com.studyroom.reservation.SeatOccupancyChanged}, which the availability cache
 *       invalidates on; this module doesn't know the cache exists.</li>
 * </ul>
 * See {@code docs/architecture.md}.
 */
package com.studyroom.reservation;

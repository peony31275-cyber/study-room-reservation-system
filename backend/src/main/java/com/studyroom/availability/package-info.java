/**
 * Seat availability queries: which seats of a room are free for an interval
 * ({@code GET /api/v1/rooms/{id}/availability}).
 *
 * <p>PostgreSQL is the source of truth. {@code AvailabilityQuery} composes the room module's view of a
 * room ({@code room.BookableSeats}) with the reservation module's view of the seats taken
 * ({@code reservation.SeatOccupancy}), and reads neither module's tables itself. What it answers is
 * informational: a booking is decided by the exclusion constraints, never by availability.
 *
 * <p>The optional Redis cache-aside layer, {@code AvailabilityCache}, is a read optimization only,
 * never consulted when deciding whether a booking is allowed. It's off by default
 * ({@code studyroom.cache.enabled}); when on, {@code AvailabilityInvalidation} invalidates a room once a
 * change to it commits, announced by the modules that own the data
 * ({@code reservation.SeatOccupancyChanged}, {@code room.RoomChanged}), so neither of them knows the
 * cache exists.
 *
 * <p>Status: the query since Phase 2, Step 13; the cache since Phase 3, Step 16 (see
 * {@code docs/architecture.md}, section 9).
 */
package com.studyroom.availability;

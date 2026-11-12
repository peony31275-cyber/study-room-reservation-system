/**
 * Seat availability queries: which seats of a room are free for an interval
 * ({@code GET /api/v1/rooms/{id}/availability}).
 *
 * <p>PostgreSQL is the source of truth. The module composes the room module's view of a room
 * ({@code room.BookableSeats}) with the reservation module's view of the seats taken
 * ({@code reservation.SeatOccupancy}), and reads neither module's tables itself. What it answers is
 * informational: a booking is decided by the exclusion constraints, never by availability. The
 * Redis cache-aside layer of Phase 3 will be a read optimization only, never consulted when
 * deciding whether a booking is allowed.
 *
 * <p>Status: the query is implemented (Phase 2, Step 13); caching is planned for Phase 3 (see
 * {@code docs/architecture.md}).
 */
package com.studyroom.availability;

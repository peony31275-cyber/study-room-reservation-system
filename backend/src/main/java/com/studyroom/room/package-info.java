/**
 * Study rooms, seats and amenities: browsing for students, management for administrators.
 *
 * <p>Status: persistence implemented in Phase 1, Step 4 ({@link com.studyroom.room.Room},
 * {@link com.studyroom.room.Seat} and their repositories). Step 9 added browsing for every signed-in
 * user: {@link com.studyroom.room.RoomController} ({@code GET /api/v1/rooms}, {@code /{id}} and
 * {@code /{id}/seats}) over {@link com.studyroom.room.RoomBrowsingService}, with filters as JPA
 * Criteria specifications ({@link com.studyroom.room.RoomSpecifications}). Step 10 added management
 * for administrators: {@link com.studyroom.room.AdminRoomController} ({@code /api/v1/admin/rooms})
 * and {@link com.studyroom.room.AdminSeatController} ({@code /api/v1/admin/seats}) over
 * {@link com.studyroom.room.RoomAdministrationService}: rooms of any status, created, changed,
 * activated and deactivated; seats added in atomic batches and changed; every update guarded by
 * optimistic locking. Nothing is ever deleted (see {@code docs/architecture.md}).
 *
 * <p>Step 13 made deactivation reservation-aware: a room or seat with a confirmed or checked-in
 * reservation that hasn't ended can't be taken out of service. The module asks through
 * {@link com.studyroom.room.ActiveReservations}, an interface it declares and the reservation module
 * implements, so it never depends on that module. {@link com.studyroom.room.BookableSeats} is its
 * side of bookings (the room and seat row locks) and of availability.
 *
 * <p>Step 16: every change to an existing room or its seats is announced as
 * {@link com.studyroom.room.RoomChanged}, which the availability cache invalidates on once the change
 * has committed. The module doesn't know who listens.
 */
package com.studyroom.room;

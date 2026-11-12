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
 */
package com.studyroom.room;

/**
 * Study rooms, seats and amenities: browsing for students, management for administrators.
 *
 * <p>Status: persistence implemented in Phase 1, Step 4 ({@link com.studyroom.room.Room},
 * {@link com.studyroom.room.Seat} and their repositories). Step 9 added browsing for every signed-in
 * user: {@link com.studyroom.room.RoomController} ({@code GET /api/v1/rooms}, {@code /{id}} and
 * {@code /{id}/seats}) over {@link com.studyroom.room.RoomBrowsingService}, with filters as JPA
 * Criteria specifications ({@link com.studyroom.room.RoomSpecifications}). The admin API follows in
 * Step 10 (see {@code docs/architecture.md}).
 */
package com.studyroom.room;

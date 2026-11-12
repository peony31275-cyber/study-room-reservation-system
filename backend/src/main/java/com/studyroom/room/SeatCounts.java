package com.studyroom.room;

/**
 * A room's seats, counted in one query.
 *
 * @param total  every seat of the room, retired ones included
 * @param active the seats in service: the room's capacity
 */
record SeatCounts(long total, long active) {
}

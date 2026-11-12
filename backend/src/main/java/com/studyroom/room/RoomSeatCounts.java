package com.studyroom.room;

/**
 * One room's seats, counted: a row of the administrators' batch count.
 *
 * @param total  every seat of the room, retired ones included
 * @param active the seats in service
 */
record RoomSeatCounts(long roomId, long total, long active) {

    SeatCounts counts() {
        return new SeatCounts(total, active);
    }
}

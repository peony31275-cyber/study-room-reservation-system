package com.studyroom.room;

/** A room's number of active seats: a row of the query that counts them for a whole page of rooms. */
record RoomSeatCount(long roomId, long activeSeats) {
}

package com.studyroom.reservation;

import com.studyroom.room.BookableSeat;
import com.studyroom.room.Room;

/** The room of a reservation, as its responses show it. */
record ReservedRoom(long id, String code, String name, int floor) {

    static ReservedRoom of(Room room) {
        return new ReservedRoom(room.getId(), room.getCode(), room.getName(), room.getFloor());
    }

    static ReservedRoom of(BookableSeat seat) {
        return new ReservedRoom(seat.roomId(), seat.roomCode(), seat.roomName(), seat.floor());
    }
}

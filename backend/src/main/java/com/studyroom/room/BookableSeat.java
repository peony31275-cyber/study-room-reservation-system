package com.studyroom.room;

import java.time.LocalTime;

/**
 * An active seat of an active room, as a booking sees it once it has locked both rows: what the
 * booking rules need (the opening hours) and what its response shows.
 *
 * @param opensAt  the room's opening time, a wall-clock time in the library's time zone
 * @param closesAt the room's closing time, after {@code opensAt}; opening hours never cross midnight
 */
public record BookableSeat(
        long seatId,
        String seatLabel,
        long roomId,
        String roomCode,
        String roomName,
        int floor,
        LocalTime opensAt,
        LocalTime closesAt) {

    static BookableSeat of(Seat seat, Room room) {
        return new BookableSeat(seat.getId(), seat.getLabel(), room.getId(), room.getCode(), room.getName(),
                room.getFloor(), room.getOpensAt(), room.getClosesAt());
    }
}

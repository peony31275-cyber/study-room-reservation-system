package com.studyroom.room;

import java.time.LocalTime;
import java.util.Comparator;
import java.util.List;

/**
 * An active room with its active seats: what availability needs to know about a room.
 *
 * @param opensAt  the room's opening time, a wall-clock time in the library's time zone
 * @param closesAt the room's closing time, after {@code opensAt}
 * @param seats    the room's active seats in natural label order (A2 before A10); empty if it has none
 */
public record BookableRoom(
        long id,
        String code,
        String name,
        int floor,
        LocalTime opensAt,
        LocalTime closesAt,
        List<ActiveSeat> seats) {

    public BookableRoom {
        seats = List.copyOf(seats);
    }

    static BookableRoom of(Room room, List<Seat> activeSeats) {
        List<ActiveSeat> seats = activeSeats.stream()
                .sorted(Comparator.comparing(Seat::getLabel, SeatLabels.NATURAL_ORDER))
                .map(seat -> new ActiveSeat(seat.getId(), seat.getLabel(), seat.hasPowerOutlet(), seat.isNearWindow()))
                .toList();
        return new BookableRoom(room.getId(), room.getCode(), room.getName(), room.getFloor(), room.getOpensAt(),
                room.getClosesAt(), seats);
    }

    /** An active seat of the room. */
    public record ActiveSeat(long id, String label, boolean hasPowerOutlet, boolean nearWindow) {
    }
}

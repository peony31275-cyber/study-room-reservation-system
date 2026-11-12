package com.studyroom.room;

import java.util.Optional;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * The room module's side of bookings and availability, for the modules that need rooms and seats
 * without reaching into this module's repositories: the reservation module, which books seats, and
 * the availability module.
 *
 * <p>Inactive rooms and retired seats don't exist here, exactly as in room browsing: they can't be
 * booked, and asking for one answers like asking for an id that doesn't exist.
 */
@Service
public class BookableSeats {

    private final RoomRepository rooms;
    private final SeatRepository seats;

    BookableSeats(RoomRepository rooms, SeatRepository seats) {
        this.rooms = rooms;
        this.seats = seats;
    }

    /**
     * Locks an active seat and its active room for a booking, in the booking's transaction, and
     * returns them; empty if the seat doesn't exist, is retired, or its room is inactive. Two
     * statements, in this order, the order every booking takes them in (docs/architecture.md,
     * section 7.3):
     *
     * <ol>
     *   <li><strong>The room, {@code FOR SHARE}.</strong> Bookings of every seat in the room share
     *       this lock and don't wait for each other. A room's deactivation locks the row
     *       {@code FOR NO KEY UPDATE}, which conflicts with it, so a booking and a deactivation of
     *       the same room always run one after the other.</li>
     *   <li><strong>The seat, {@code FOR NO KEY UPDATE}.</strong> The lock conflicts with itself, so
     *       bookings of the same seat queue here, and each one inserts only after the previous one
     *       has committed. The seat's retirement takes the same lock. It doesn't conflict with the
     *       {@code FOR KEY SHARE} lock that the reservation's foreign-key check takes.</li>
     * </ol>
     *
     * <p>Each statement reads {@code active} together with its lock. If a deactivation is under way,
     * the statement waits for it and then reads the row as committed, so a booking never goes ahead
     * against a room or seat that a committed deactivation has taken out of service. The seat's room
     * is found by its id: a seat never changes rooms (a trigger in V2 enforces it), so reading it
     * needs no lock.
     *
     * @throws org.springframework.transaction.IllegalTransactionStateException outside a transaction,
     *         where the locks would be released at once
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public Optional<BookableSeat> lockForBooking(long seatId) {
        Optional<Room> room = rooms.lockActiveRoomOfSeatForShare(seatId);
        if (room.isEmpty()) {
            return Optional.empty();
        }
        return seats.lockActiveForUpdate(seatId).map(seat -> BookableSeat.of(seat, room.get()));
    }

    /**
     * The active room with this id and its active seats, for availability; empty if no active room
     * has this id. Two queries, however many seats: the room, then its active seats. No lock: what
     * availability shows is informational, and a booking checks everything again under its locks.
     */
    @Transactional(readOnly = true)
    public Optional<BookableRoom> findBookableRoom(long roomId) {
        return rooms.findByIdAndActiveTrue(roomId)
                .map(room -> BookableRoom.of(room, seats.findByRoom_IdAndActiveTrueOrderByLabel(roomId)));
    }
}

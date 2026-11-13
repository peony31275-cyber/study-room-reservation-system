package com.studyroom.availability;

import com.studyroom.common.error.ResourceNotFoundException;
import com.studyroom.reservation.BookingPolicy;
import com.studyroom.reservation.SeatOccupancy;
import com.studyroom.room.BookableRoom;
import com.studyroom.room.BookableSeats;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Which seats of a room are free for an interval, from PostgreSQL: the room's active seats, minus
 * those with an active reservation that overlaps it. It composes the room module's view of the room
 * ({@link BookableSeats}) and the reservation module's ({@link SeatOccupancy}), and reads neither
 * module's tables itself.
 *
 * <p><strong>Three queries, however many seats or reservations:</strong> the room, its active seats,
 * and the ids of the seats that are taken (only ids, from the exclusion constraint's GiST index). The
 * subtraction happens in Java over one room's seats; no reservation is loaded. One read-only
 * transaction at READ COMMITTED.
 *
 * <p>What a miss of the cache asks, and what every request asks when caching is off
 * ({@link AvailabilityService}).
 */
@Service
@Transactional(readOnly = true)
class AvailabilityQuery {

    private final BookableSeats rooms;
    private final SeatOccupancy occupancy;
    private final BookingPolicy policy;

    AvailabilityQuery(BookableSeats rooms, SeatOccupancy occupancy, BookingPolicy policy) {
        this.rooms = rooms;
        this.occupancy = occupancy;
        this.policy = policy;
    }

    /**
     * The room's seats that are free for the half-open interval [{@code start}, {@code end}), with the
     * room's opening hours. The interval's own rules (grid, duration, past, horizon) are the caller's
     * to check first; the opening hours are checked here, since they're the room's.
     *
     * @throws ResourceNotFoundException if no active room has this id (an inactive room answers
     *         exactly like an unknown one)
     * @throws com.studyroom.common.error.BusinessRuleViolationException if the interval lies outside
     *         the room's opening hours
     */
    public Availability find(long roomId, Instant start, Instant end) {
        BookableRoom room = rooms.findBookableRoom(roomId).orElseThrow(() -> ResourceNotFoundException.of("Room", roomId));
        policy.checkOpeningHours(start, end, room.opensAt(), room.closesAt());
        Set<Long> taken = room.seats().isEmpty() ? Set.of() : occupancy.occupiedSeatIds(roomId, start, end);
        List<AvailableSeatResponse> free = room.seats().stream()
                .filter(seat -> !taken.contains(seat.id()))
                .map(AvailableSeatResponse::of)
                .toList();
        RoomAvailabilityResponse response = new RoomAvailabilityResponse(room.id(), room.code(), room.name(), start, end,
                room.seats().size(), free);
        return new Availability(response, room.opensAt(), room.closesAt());
    }
}

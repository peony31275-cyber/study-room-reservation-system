package com.studyroom.availability;

import com.studyroom.common.error.ResourceNotFoundException;
import com.studyroom.reservation.BookingPolicy;
import com.studyroom.reservation.SeatOccupancy;
import com.studyroom.room.BookableRoom;
import com.studyroom.room.BookableSeats;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Which seats of a room are free for an interval: the room's active seats, minus those with an
 * active reservation that overlaps it. It composes the room module's view of the room
 * ({@link BookableSeats}) and the reservation module's ({@link SeatOccupancy}), and reads neither
 * module's tables itself.
 *
 * <p><strong>Three queries, however many seats or reservations:</strong> the room, its active seats,
 * and the ids of the seats that are taken (only ids, from the exclusion constraint's GiST index). The
 * subtraction happens in Java over one room's seats; no reservation is loaded.
 *
 * <p><strong>The interval must be bookable</strong>, by the same rules as a booking
 * ({@link BookingPolicy}): on the slot grid, not too long, not in the past, within the horizon, and
 * within the room's opening hours. So a seat listed as free is one the caller could book for exactly
 * that interval right now, quota permitting.
 *
 * <p><strong>Informational only.</strong> One read-only transaction at READ COMMITTED; by the time a
 * booking arrives, a listed seat may be taken. The booking's exclusion constraints decide.
 */
@Service
@Transactional(readOnly = true)
class AvailabilityService {

    private final BookableSeats rooms;
    private final SeatOccupancy occupancy;
    private final BookingPolicy policy;
    private final Clock clock;

    AvailabilityService(BookableSeats rooms, SeatOccupancy occupancy, BookingPolicy policy, Clock clock) {
        this.rooms = rooms;
        this.occupancy = occupancy;
        this.policy = policy;
        this.clock = clock;
    }

    /**
     * The room's seats that are free for the half-open interval [{@code start}, {@code end}).
     *
     * @throws ResourceNotFoundException if no active room has this id (an inactive room answers
     *         exactly like an unknown one)
     * @throws com.studyroom.common.error.BusinessRuleViolationException if the interval breaks a
     *         booking rule
     */
    public RoomAvailabilityResponse findAvailableSeats(long roomId, Instant start, Instant end) {
        policy.checkInterval(start, end, clock.instant());
        BookableRoom room = rooms.findBookableRoom(roomId).orElseThrow(() -> ResourceNotFoundException.of("Room", roomId));
        policy.checkOpeningHours(start, end, room.opensAt(), room.closesAt());
        Set<Long> taken = room.seats().isEmpty() ? Set.of() : occupancy.occupiedSeatIds(roomId, start, end);
        List<AvailableSeatResponse> free = room.seats().stream()
                .filter(seat -> !taken.contains(seat.id()))
                .map(AvailableSeatResponse::of)
                .toList();
        return new RoomAvailabilityResponse(room.id(), room.code(), room.name(), start, end, room.seats().size(), free);
    }
}

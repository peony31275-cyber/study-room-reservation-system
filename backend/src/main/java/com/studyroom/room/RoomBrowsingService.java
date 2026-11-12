package com.studyroom.room;

import com.studyroom.common.error.ResourceNotFoundException;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Room browsing for every signed-in user: searching rooms, a room's details, and its seats.
 *
 * <p><strong>Only active rooms exist here.</strong> An inactive room is never listed, and asking for
 * one by id answers exactly like an unknown id, whoever asks. Retired seats are left out the same
 * way.
 *
 * <p><strong>A fixed number of queries per call</strong>, whatever the size of the result, each call
 * in one read-only transaction:
 * <ul>
 *   <li>search: the page of rooms, filtered, sorted and paginated by PostgreSQL; its total, unless
 *       the page itself shows it; then the amenities and the active-seat counts of exactly that
 *       page's rooms, in one query each</li>
 *   <li>details: the room with its amenities; then its seat counts</li>
 *   <li>seats: the active seats of the room if it's active; and only when there are none, whether
 *       the room exists, which tells an empty list from a 404</li>
 * </ul>
 */
@Service
@Transactional(readOnly = true)
class RoomBrowsingService {

    private final RoomRepository rooms;
    private final SeatRepository seats;

    RoomBrowsingService(RoomRepository rooms, SeatRepository seats) {
        this.rooms = rooms;
        this.seats = seats;
    }

    /**
     * One page of the active rooms matching the criteria.
     *
     * @param page zero-based; a page past the last one is empty but keeps the totals
     * @param size at least 1
     */
    public Page<RoomSummaryResponse> search(RoomSearchCriteria criteria, int page, int size, RoomSort sort) {
        Page<Room> found = rooms.findAll(RoomSpecifications.matching(criteria), PageRequest.of(page, size, sort.toSort()));
        List<Long> roomIds = found.getContent().stream().map(Room::getId).toList();
        // An empty page needs no further queries.
        Map<Long, Set<Amenity>> amenities = roomIds.isEmpty() ? Map.of() : amenitiesOf(roomIds);
        Map<Long, Long> activeSeats = roomIds.isEmpty() ? Map.of() : activeSeatsOf(roomIds);
        return found.map(room -> RoomSummaryResponse.of(room,
                amenities.getOrDefault(room.getId(), Set.of()), activeSeats.getOrDefault(room.getId(), 0L)));
    }

    /**
     * The active room with this id.
     *
     * @throws ResourceNotFoundException if no active room has this id
     */
    public RoomDetailsResponse getRoom(long id) {
        Room room = rooms.findActiveById(id).orElseThrow(() -> notFound(id));
        return RoomDetailsResponse.of(room, seats.countSeatsOfRoom(id));
    }

    /**
     * The active seats of the active room with this id, in natural label order ({@link SeatLabels});
     * empty if the room has none.
     *
     * @throws ResourceNotFoundException if no active room has this id
     */
    public List<SeatResponse> getActiveSeats(long roomId) {
        List<Seat> found = seats.findActiveSeatsOfActiveRoom(roomId);
        if (found.isEmpty() && !rooms.existsByIdAndActiveTrue(roomId)) {
            throw notFound(roomId);
        }
        return found.stream()
                .sorted(Comparator.comparing(Seat::getLabel, SeatLabels.NATURAL_ORDER))
                .map(SeatResponse::of)
                .toList();
    }

    private Map<Long, Set<Amenity>> amenitiesOf(List<Long> roomIds) {
        Map<Long, Set<Amenity>> byRoom = new HashMap<>();
        for (RoomAmenity row : rooms.findAmenitiesOfRooms(roomIds)) {
            byRoom.computeIfAbsent(row.roomId(), id -> EnumSet.noneOf(Amenity.class)).add(row.amenity());
        }
        return byRoom;
    }

    private Map<Long, Long> activeSeatsOf(List<Long> roomIds) {
        Map<Long, Long> byRoom = new HashMap<>();
        for (RoomSeatCount row : seats.countActiveSeatsOfRooms(roomIds)) {
            byRoom.put(row.roomId(), row.activeSeats());
        }
        return byRoom;
    }

    /** The same answer for a room that doesn't exist and one that's inactive. */
    private static ResourceNotFoundException notFound(long id) {
        return ResourceNotFoundException.of("Room", id);
    }
}

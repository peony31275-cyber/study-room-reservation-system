package com.studyroom.room;

import java.util.Collection;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;
import org.springframework.data.jpa.repository.Query;

/**
 * Spring Data JPA repository for {@link Room}. Lookup by id, saving and updating come from
 * {@link JpaRepository}; filtered, sorted and paginated searches from
 * {@link JpaSpecificationExecutor} with {@link RoomSpecifications}.
 *
 * <p>Package-private on purpose. Other modules go through the room module's services, never
 * through this repository directly.
 */
interface RoomRepository extends JpaRepository<Room, Long>, JpaSpecificationExecutor<Room> {

    /**
     * Finds the room with the given code.
     *
     * @param normalizedCode a code in the form produced by {@link Room#normalizeCode(String)}
     */
    Optional<Room> findByCode(String normalizedCode);

    /**
     * Tells whether a room with the given code exists.
     *
     * @param normalizedCode a code in the form produced by {@link Room#normalizeCode(String)}
     */
    boolean existsByCode(String normalizedCode);

    /**
     * The room with this id if it's active, with its amenities loaded by the same query. A fetch
     * join is safe here: the query isn't paginated, and it returns at most one room.
     */
    @Query("select r from Room r left join fetch r.amenities where r.id = :id and r.active = true")
    Optional<Room> findActiveById(long id);

    /** Tells whether an active room has this id. */
    boolean existsByIdAndActiveTrue(long id);

    /** The room with this id if it's active, without its amenities. */
    Optional<Room> findByIdAndActiveTrue(long id);

    /*
     * The row locks below are native SQL, so each lock mode is exactly the one written here, whatever
     * Hibernate's dialect would choose for a JPA lock mode. Each statement reads the row together with
     * its lock: when another transaction is changing the row, it waits for that transaction, then reads
     * the row as it was committed (and re-checks the WHERE clause against it).
     */

    /**
     * The room of this seat, locked {@code FOR SHARE}, if the room is active; empty if the seat
     * doesn't exist or its room is inactive. A booking's room lock (see
     * {@link BookableSeats#lockForBooking}): shared by every booking in the room, and conflicting with
     * a deactivation's {@link #lockForUpdate}.
     */
    @Query(value = """
            SELECT * FROM room
            WHERE id = (SELECT room_id FROM seat WHERE id = :seatId) AND active
            FOR SHARE
            """, nativeQuery = true)
    Optional<Room> lockActiveRoomOfSeatForShare(long seatId);

    /**
     * The room with this id, active or not, locked {@code FOR NO KEY UPDATE}: the lock a
     * deactivation takes before it looks for reservations. It waits for every booking in the room
     * that holds its shared lock, and every later booking waits for it.
     */
    @Query(value = "SELECT * FROM room WHERE id = :id FOR NO KEY UPDATE", nativeQuery = true)
    Optional<Room> lockForUpdate(long id);

    /**
     * The room with this id, active or not, with its amenities loaded by the same query: for
     * administrators, who see every room. A fetch join is safe for the same reasons as in
     * {@link #findActiveById}.
     */
    @Query("select r from Room r left join fetch r.amenities where r.id = :id")
    Optional<Room> findWithAmenitiesById(long id);

    /**
     * The amenities of these rooms in a single query, however many rooms there are: one row per room
     * and amenity, none for a room without amenities. A page of search results loads its amenities
     * this way instead of once per room.
     */
    @Query("select new com.studyroom.room.RoomAmenity(r.id, a) from Room r join r.amenities a where r.id in :roomIds")
    List<RoomAmenity> findAmenitiesOfRooms(Collection<Long> roomIds);

    /**
     * {@link #findAmenitiesOfRooms} by room id, still a single query. A room without amenities has
     * no entry.
     */
    default Map<Long, Set<Amenity>> findAmenitiesByRoomId(Collection<Long> roomIds) {
        Map<Long, Set<Amenity>> byRoom = new HashMap<>();
        for (RoomAmenity row : findAmenitiesOfRooms(roomIds)) {
            byRoom.computeIfAbsent(row.roomId(), id -> EnumSet.noneOf(Amenity.class)).add(row.amenity());
        }
        return byRoom;
    }
}

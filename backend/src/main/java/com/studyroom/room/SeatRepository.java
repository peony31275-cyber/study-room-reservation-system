package com.studyroom.room;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

/**
 * Spring Data JPA repository for {@link Seat}. Lookup by id, saving and updating come from
 * {@link JpaRepository}.
 *
 * <p>{@code Room_Id} in the method names marks an explicit property traversal (seat → room → id),
 * which filters on the {@code room_id} foreign key without joining {@code room}. A plain
 * {@code RoomId} would resolve to {@link Seat#getRoomId()}, which isn't a mapped attribute.
 *
 * <p>Package-private on purpose. Other modules go through the room module's services.
 */
interface SeatRepository extends JpaRepository<Seat, Long> {

    /** All seats of a room, including retired ones, ordered by label. */
    List<Seat> findByRoom_IdOrderByLabel(Long roomId);

    /** The active (bookable) seats of a room, ordered by label. */
    List<Seat> findByRoom_IdAndActiveTrueOrderByLabel(Long roomId);

    /**
     * Finds a seat by its label within a room.
     *
     * @param normalizedLabel a label in the form produced by {@link Seat#normalizeLabel(String)}
     */
    Optional<Seat> findByRoom_IdAndLabel(Long roomId, String normalizedLabel);

    /** The room's capacity: the number of its active seats. */
    long countByRoom_IdAndActiveTrue(Long roomId);

    /*
     * Row locks, as native SQL for the same reason as in RoomRepository: the lock mode is exactly the
     * one written. FOR NO KEY UPDATE conflicts with itself and with updates of the row, not with the
     * FOR KEY SHARE locks of foreign-key checks, such as a new reservation's.
     */

    /**
     * The seat with this id, locked {@code FOR NO KEY UPDATE}, if it's active: a booking's seat
     * lock (see {@link BookableSeats#lockForBooking}). Bookings of the same seat queue on it.
     */
    @Query(value = "SELECT * FROM seat WHERE id = :id AND active FOR NO KEY UPDATE", nativeQuery = true)
    Optional<Seat> lockActiveForUpdate(long id);

    /**
     * The seat with this id, active or not, locked {@code FOR NO KEY UPDATE}: the lock a retirement
     * takes before it looks for reservations. It waits for a booking of the seat under way, and
     * every later booking of the seat waits for it.
     */
    @Query(value = "SELECT * FROM seat WHERE id = :id FOR NO KEY UPDATE", nativeQuery = true)
    Optional<Seat> lockForUpdate(long id);

    /**
     * The active seats of a room, if that room is active itself; empty for a missing or inactive room,
     * and for an active room without active seats. Room and seats are checked in the same statement.
     */
    @Query("select s from Seat s where s.room.id = :roomId and s.active = true and s.room.active = true")
    List<Seat> findActiveSeatsOfActiveRoom(long roomId);

    /**
     * The number of active seats of each of these rooms, in a single query however many rooms there
     * are. A room without active seats has no row. A page of search results counts its seats this
     * way instead of once per room.
     */
    @Query("""
            select new com.studyroom.room.RoomSeatCount(s.room.id, count(*))
            from Seat s
            where s.room.id in :roomIds and s.active = true
            group by s.room.id
            """)
    List<RoomSeatCount> countActiveSeatsOfRooms(Collection<Long> roomIds);

    /**
     * All seats and active seats of each of these rooms, in a single query however many rooms there
     * are. A room without seats has no row. The administrators' room list counts its seats this way.
     */
    @Query("""
            select new com.studyroom.room.RoomSeatCounts(s.room.id, count(*), count(case when s.active = true then 1 end))
            from Seat s
            where s.room.id in :roomIds
            group by s.room.id
            """)
    List<RoomSeatCounts> countSeatsOfRooms(Collection<Long> roomIds);

    /**
     * Which of these labels the room's seats already have, retired seats included: they keep their
     * labels, and {@code seat_room_label_unique} covers them too.
     *
     * @param normalizedLabels labels in the form produced by {@link Seat#normalizeLabel(String)}
     */
    @Query("select s.label from Seat s where s.room.id = :roomId and s.label in :normalizedLabels")
    List<String> findLabelsInRoom(long roomId, Collection<String> normalizedLabels);

    /** All seats of a room and its active ones, counted in a single query. */
    @Query("""
            select new com.studyroom.room.SeatCounts(count(*), count(case when s.active = true then 1 end))
            from Seat s
            where s.room.id = :roomId
            """)
    SeatCounts countSeatsOfRoom(long roomId);
}

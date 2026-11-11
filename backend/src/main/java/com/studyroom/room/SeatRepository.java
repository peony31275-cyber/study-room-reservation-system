package com.studyroom.room;

import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;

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
}

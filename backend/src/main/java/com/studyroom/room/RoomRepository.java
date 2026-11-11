package com.studyroom.room;

import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;

/**
 * Spring Data JPA repository for {@link Room}. Lookup by id, saving and updating come from
 * {@link JpaRepository}.
 *
 * <p>Package-private on purpose. Other modules go through the room module's services (added with
 * the room APIs), never through this repository directly.
 */
interface RoomRepository extends JpaRepository<Room, Long> {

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
}

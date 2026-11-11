package com.studyroom.room;

import static com.studyroom.support.PostgresError.FOREIGN_KEY_VIOLATION;
import static com.studyroom.support.PostgresError.RESTRICT_VIOLATION;
import static com.studyroom.support.PostgresError.UNIQUE_VIOLATION;
import static com.studyroom.support.PostgresError.assertRejected;
import static com.studyroom.support.TestClockConfiguration.START;
import static org.assertj.core.api.Assertions.assertThat;

import com.studyroom.support.MutableClock;
import com.studyroom.support.PostgresJpaTest;
import jakarta.persistence.EntityManager;
import java.time.Duration;
import java.time.LocalTime;
import java.util.Map;
import javax.sql.DataSource;
import org.hibernate.Hibernate;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * {@link SeatRepository} and the {@link Seat} mapping against real PostgreSQL.
 *
 * <p>Writes are flushed, so the SQL runs inside the test transaction (rolled back afterwards).
 * The persistence context is cleared before reads, so values come from the database.
 */
@PostgresJpaTest
class SeatRepositoryIT {

    @Autowired
    private SeatRepository seats;

    @Autowired
    private RoomRepository rooms;

    @Autowired
    private EntityManager entityManager;

    @Autowired
    private MutableClock clock;

    @Autowired
    private DataSource dataSource;

    private JdbcTemplate jdbc;

    private Room roomA;
    private Room roomB;

    @BeforeEach
    void setUp() {
        clock.setInstant(START);
        jdbc = new JdbcTemplate(dataSource);
        roomA = rooms.saveAndFlush(newRoom("SEAT-A"));
        roomB = rooms.saveAndFlush(newRoom("SEAT-B"));
    }

    @Test
    void savesASeat() {
        Long id = seats.saveAndFlush(new Seat(roomA, " a1 ", true, false)).getId();

        Map<String, Object> row = jdbc.queryForMap(
                "SELECT room_id, label, has_power_outlet, near_window, active, version FROM seat WHERE id = ?", id);
        assertThat(row).containsExactlyInAnyOrderEntriesOf(Map.of(
                "room_id", roomA.getId(),
                "label", "A1",
                "has_power_outlet", true,
                "near_window", false,
                "active", true,
                "version", 0L));
    }

    @Test
    void findsAllSeatsOfARoomOrderedByLabel() {
        seats.saveAndFlush(new Seat(roomA, "A2", false, false));
        seats.saveAndFlush(new Seat(roomA, "A1", false, true));
        seats.saveAndFlush(retired(new Seat(roomA, "A3", false, false)));
        seats.saveAndFlush(new Seat(roomB, "B1", false, false));
        entityManager.clear();

        assertThat(seats.findByRoom_IdOrderByLabel(roomA.getId()))
                .extracting(Seat::getLabel)
                .containsExactly("A1", "A2", "A3");
    }

    @Test
    void findsOnlyTheActiveSeatsOfARoom() {
        seats.saveAndFlush(new Seat(roomA, "A1", false, false));
        seats.saveAndFlush(retired(new Seat(roomA, "A2", false, false)));
        seats.saveAndFlush(new Seat(roomA, "A3", false, false));
        entityManager.clear();

        assertThat(seats.findByRoom_IdAndActiveTrueOrderByLabel(roomA.getId()))
                .extracting(Seat::getLabel)
                .containsExactly("A1", "A3");
    }

    @Test
    void findsASeatByRoomAndNormalizedLabel() {
        seats.saveAndFlush(new Seat(roomA, "W-03", false, true));
        entityManager.clear();

        assertThat(seats.findByRoom_IdAndLabel(roomA.getId(), Seat.normalizeLabel(" w-03 ")))
                .hasValueSatisfying(seat -> assertThat(seat.isNearWindow()).isTrue());
        assertThat(seats.findByRoom_IdAndLabel(roomB.getId(), "W-03")).as("other room").isEmpty();
    }

    @Test
    void rejectsADuplicateLabelInTheSameRoomEvenWithDifferentCapitalization() {
        seats.saveAndFlush(new Seat(roomA, "A1", false, false));

        var error = assertRejected(() -> seats.saveAndFlush(new Seat(roomA, "a1", true, true)), UNIQUE_VIOLATION);

        assertThat(error.constraint()).isEqualTo("seat_room_label_unique");
    }

    @Test
    void allowsTheSameLabelInDifferentRooms() {
        seats.saveAndFlush(new Seat(roomA, "C1", false, false));
        seats.saveAndFlush(new Seat(roomB, "C1", false, false));

        assertThat(jdbc.queryForObject("SELECT count(*) FROM seat WHERE label = 'C1'", Integer.class)).isEqualTo(2);
    }

    @Test
    void rejectsASeatWhoseRoomDoesNotExist() {
        Room missingRoom = entityManager.getReference(Room.class, Long.MAX_VALUE);

        var error = assertRejected(
                () -> seats.saveAndFlush(new Seat(missingRoom, "X1", false, false)), FOREIGN_KEY_VIOLATION);

        assertThat(error.constraint()).isEqualTo("seat_room_fk");
    }

    @Test
    void deactivatedSeatsRemainPersisted() {
        Long id = seats.saveAndFlush(new Seat(roomA, "R1", false, false)).getId();

        seats.findById(id).orElseThrow().deactivate();
        seats.flush();
        entityManager.clear();

        assertThat(seats.findById(id)).hasValueSatisfying(seat -> assertThat(seat.isActive()).isFalse());
        assertThat(seats.findByRoom_IdOrderByLabel(roomA.getId())).extracting(Seat::getLabel).containsExactly("R1");
        assertThat(seats.findByRoom_IdAndActiveTrueOrderByLabel(roomA.getId())).isEmpty();
    }

    @Test
    void countsOnlyActiveSeatsAsTheRoomsCapacity() {
        seats.saveAndFlush(new Seat(roomA, "A1", false, false));
        seats.saveAndFlush(new Seat(roomA, "A2", false, false));
        seats.saveAndFlush(retired(new Seat(roomA, "A3", false, false)));
        seats.saveAndFlush(new Seat(roomB, "B1", false, false));
        Room emptyRoom = rooms.saveAndFlush(newRoom("SEAT-EMPTY"));

        assertThat(seats.countByRoom_IdAndActiveTrue(roomA.getId())).isEqualTo(2);
        assertThat(seats.countByRoom_IdAndActiveTrue(roomB.getId())).isEqualTo(1);
        assertThat(seats.countByRoom_IdAndActiveTrue(emptyRoom.getId())).isZero();
    }

    @Test
    void aRoomWithSeatsCannotBeDeleted() {
        seats.saveAndFlush(new Seat(roomA, "A1", false, false));
        // Start from an empty persistence context, so Hibernate doesn't know about the seat and
        // really sends the DELETE: the database, not Hibernate, has to refuse it.
        entityManager.clear();
        Room room = rooms.findById(roomA.getId()).orElseThrow();

        var error = assertRejected(() -> {
            rooms.delete(room);
            rooms.flush();
        }, RESTRICT_VIOLATION);

        assertThat(error.constraint()).isEqualTo("seat_room_fk");
    }

    @Test
    void versionIncrementsOnEveryUpdate() {
        Seat seat = seats.saveAndFlush(new Seat(roomA, "V1", false, false));
        assertThat(seat.getVersion()).isZero();

        seat.changeFeatures(true, true);
        seats.flush();
        assertThat(seat.getVersion()).isEqualTo(1);

        seat.deactivate();
        seats.flush();
        assertThat(seat.getVersion()).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT version FROM seat WHERE id = ?", Long.class, seat.getId())).isEqualTo(2);
    }

    @Test
    void persistsAuditTimestampsAndAdvancesUpdatedAtOnChange() {
        Long id = seats.saveAndFlush(new Seat(roomA, "T1", false, false)).getId();
        clock.advanceBy(Duration.ofMinutes(30));

        seats.findById(id).orElseThrow().relabel("T2");
        seats.flush();
        entityManager.clear();

        Seat reloaded = seats.findById(id).orElseThrow();
        assertThat(reloaded.getLabel()).isEqualTo("T2");
        assertThat(reloaded.getCreatedAt()).isEqualTo(START);
        assertThat(reloaded.getUpdatedAt()).isEqualTo(START.plus(Duration.ofMinutes(30)));
    }

    @Test
    void loadingASeatDoesNotLoadItsRoom() {
        Long id = seats.saveAndFlush(new Seat(roomA, "L1", false, false)).getId();
        entityManager.clear();

        Seat seat = seats.findById(id).orElseThrow();

        assertThat(Hibernate.isInitialized(seat.getRoom())).as("room is a lazy reference").isFalse();
        assertThat(seat.getRoomId()).isEqualTo(roomA.getId());
        assertThat(Hibernate.isInitialized(seat.getRoom())).as("reading its id doesn't load it").isFalse();
    }

    private static Room newRoom(String code) {
        return new Room(code, "Seat Test Room", 1, RoomType.QUIET, LocalTime.of(8, 0), LocalTime.of(22, 0));
    }

    private static Seat retired(Seat seat) {
        seat.deactivate();
        return seat;
    }
}

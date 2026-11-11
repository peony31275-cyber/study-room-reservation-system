package com.studyroom.room;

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
import java.util.TimeZone;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * {@link RoomRepository} and the {@link Room} mapping, including amenities, against real
 * PostgreSQL.
 *
 * <p>Writes are flushed, so the SQL runs inside the test transaction (rolled back afterwards).
 * The persistence context is cleared before reads, so values come from the database.
 */
@PostgresJpaTest
class RoomRepositoryIT {

    private static final LocalTime EIGHT = LocalTime.of(8, 0);
    private static final LocalTime TWENTY_TWO = LocalTime.of(22, 0);

    @Autowired
    private RoomRepository rooms;

    @Autowired
    private EntityManager entityManager;

    @Autowired
    private MutableClock clock;

    @Autowired
    private DataSource dataSource;

    private JdbcTemplate jdbc;

    @BeforeEach
    void setUp() {
        clock.setInstant(START);
        jdbc = new JdbcTemplate(dataSource);
    }

    @Test
    void savesARoomWithAllItsColumns() {
        Room room = new Room("L2-Q03", "Quiet Room 3", 2, RoomType.QUIET, EIGHT, TWENTY_TWO);
        room.changeDescription("Silent study; no phone calls");

        Long id = rooms.saveAndFlush(room).getId();

        assertThat(id).isNotNull();
        Map<String, Object> row = jdbc.queryForMap("""
                SELECT code, name, floor::int AS floor, room_type, description,
                       opens_at::text AS opens_at, closes_at::text AS closes_at, active, version
                FROM room WHERE id = ?
                """, id);
        assertThat(row).containsExactlyInAnyOrderEntriesOf(Map.of(
                "code", "L2-Q03",
                "name", "Quiet Room 3",
                "floor", 2,
                "room_type", "QUIET",
                "description", "Silent study; no phone calls",
                "opens_at", "08:00:00",
                "closes_at", "22:00:00",
                "active", true,
                "version", 0L));
    }

    @Test
    void storesOpeningHoursAsWallClockTimesWhateverTheJvmTimeZone() {
        // Regression test: opening hours are local wall-clock times and must never be shifted by a
        // time-zone conversion. The test JVMs deliberately run outside UTC (see pom.xml), so any
        // such shift would show up here.
        assertThat(TimeZone.getDefault().getRawOffset()).as("test JVM runs outside UTC").isNotZero();

        Long id = rooms.saveAndFlush(new Room("TZ-1", "Time Zone Room", 1, RoomType.QUIET,
                LocalTime.of(7, 30), LocalTime.of(23, 15))).getId();
        entityManager.clear();

        assertThat(jdbc.queryForObject(
                        "SELECT opens_at::text || '-' || closes_at::text FROM room WHERE id = ?", String.class, id))
                .isEqualTo("07:30:00-23:15:00");
        Room reloaded = rooms.findById(id).orElseThrow();
        assertThat(reloaded.getOpensAt()).isEqualTo(LocalTime.of(7, 30));
        assertThat(reloaded.getClosesAt()).isEqualTo(LocalTime.of(23, 15));
    }

    @Test
    void findsARoomById() {
        Long id = rooms.saveAndFlush(new Room("L1-G01", "Group Room 1", 1, RoomType.GROUP, EIGHT, TWENTY_TWO)).getId();
        entityManager.clear();

        Room found = rooms.findById(id).orElseThrow();

        assertThat(found.getCode()).isEqualTo("L1-G01");
        assertThat(found.getName()).isEqualTo("Group Room 1");
        assertThat(found.getFloor()).isEqualTo(1);
        assertThat(found.getType()).isEqualTo(RoomType.GROUP);
        assertThat(found.getOpensAt()).isEqualTo(EIGHT);
        assertThat(found.getClosesAt()).isEqualTo(TWENTY_TWO);
        assertThat(found.getDescription()).isNull();
        assertThat(found.isActive()).isTrue();
    }

    @Test
    void findsARoomByNormalizedCode() {
        rooms.saveAndFlush(newRoom("l1-g02"));
        entityManager.clear();

        assertThat(rooms.findByCode(Room.normalizeCode(" L1-g02 ")))
                .hasValueSatisfying(room -> assertThat(room.getCode()).isEqualTo("L1-G02"));
        assertThat(rooms.existsByCode("L1-G02")).isTrue();
        assertThat(rooms.existsByCode("NO-SUCH-ROOM")).isFalse();
        assertThat(rooms.findByCode("NO-SUCH-ROOM")).isEmpty();
    }

    @Test
    void rejectsADuplicateCodeEvenWithDifferentCapitalization() {
        rooms.saveAndFlush(newRoom("C2-01"));

        // The entity normalizes the code, so PostgreSQL sees an exact duplicate.
        var error = assertRejected(() -> rooms.saveAndFlush(newRoom("c2-01")), UNIQUE_VIOLATION);

        assertThat(error.constraint()).isEqualTo("room_code_unique");
    }

    @Test
    void persistsAuditTimestampsFromTheApplicationClock() {
        Long id = rooms.saveAndFlush(newRoom("T-01")).getId();
        entityManager.clear();

        Room reloaded = rooms.findById(id).orElseThrow();

        assertThat(reloaded.getCreatedAt()).isEqualTo(START);
        assertThat(reloaded.getUpdatedAt()).isEqualTo(START);
    }

    @Test
    void modificationAdvancesUpdatedAtAndKeepsCreatedAt() {
        Long id = rooms.saveAndFlush(newRoom("T-02")).getId();
        clock.advanceBy(Duration.ofHours(2));

        rooms.findById(id).orElseThrow().rename("Renamed Room");
        rooms.flush();
        entityManager.clear();

        Room reloaded = rooms.findById(id).orElseThrow();
        assertThat(reloaded.getName()).isEqualTo("Renamed Room");
        assertThat(reloaded.getCreatedAt()).isEqualTo(START);
        assertThat(reloaded.getUpdatedAt()).isEqualTo(START.plus(Duration.ofHours(2)));
    }

    @Test
    void persistsAndLoadsMultipleAmenities() {
        Room room = newRoom("AM-01");
        room.addAmenity(Amenity.WHITEBOARD);
        room.addAmenity(Amenity.PROJECTOR);
        room.addAmenity(Amenity.MONITOR);
        Long id = rooms.saveAndFlush(room).getId();
        entityManager.clear();

        assertThat(rooms.findById(id).orElseThrow().getAmenities())
                .containsExactly(Amenity.WHITEBOARD, Amenity.PROJECTOR, Amenity.MONITOR);
        assertThat(jdbc.queryForList(
                        "SELECT amenity FROM room_amenity WHERE room_id = ? ORDER BY amenity", String.class, id))
                .containsExactly("MONITOR", "PROJECTOR", "WHITEBOARD");
    }

    @Test
    void anAmenityAddedTwiceIsStoredOnce() {
        Room room = newRoom("AM-02");
        room.addAmenity(Amenity.DISPLAY_SCREEN);
        room.addAmenity(Amenity.DISPLAY_SCREEN);

        Long id = rooms.saveAndFlush(room).getId();

        assertThat(jdbc.queryForObject("SELECT count(*) FROM room_amenity WHERE room_id = ?", Integer.class, id))
                .isEqualTo(1);
    }

    @Test
    void removingAnAmenityDeletesOnlyThatRow() {
        Room room = newRoom("AM-03");
        room.addAmenity(Amenity.WHITEBOARD);
        room.addAmenity(Amenity.MONITOR);
        Long id = rooms.saveAndFlush(room).getId();

        rooms.findById(id).orElseThrow().removeAmenity(Amenity.MONITOR);
        rooms.flush();

        assertThat(jdbc.queryForList("SELECT amenity FROM room_amenity WHERE room_id = ?", String.class, id))
                .containsExactly("WHITEBOARD");
    }

    @Test
    void versionIncrementsOnEveryUpdate() {
        Room room = rooms.saveAndFlush(newRoom("V-01"));
        assertThat(room.getVersion()).isZero();

        room.rename("First Rename");
        rooms.flush();
        assertThat(room.getVersion()).isEqualTo(1);

        room.changeOpeningHours(LocalTime.of(9, 0), LocalTime.of(21, 0));
        rooms.flush();
        assertThat(room.getVersion()).isEqualTo(2);
        assertThat(storedVersion(room.getId())).isEqualTo(2);
    }

    @Test
    void anAmenityChangeAlsoCountsAsAnUpdate() {
        Room room = rooms.saveAndFlush(newRoom("V-02"));
        clock.advanceBy(Duration.ofMinutes(5));

        room.addAmenity(Amenity.PROJECTOR);
        rooms.flush();

        assertThat(storedVersion(room.getId())).isEqualTo(1);
        entityManager.clear();
        assertThat(rooms.findById(room.getId()).orElseThrow().getUpdatedAt())
                .isEqualTo(START.plus(Duration.ofMinutes(5)));
    }

    @Test
    void aDeactivatedRoomStaysPersisted() {
        Room room = rooms.saveAndFlush(newRoom("D-01"));

        room.deactivate();
        rooms.flush();
        entityManager.clear();

        assertThat(rooms.findById(room.getId())).hasValueSatisfying(r -> assertThat(r.isActive()).isFalse());
    }

    private static Room newRoom(String code) {
        return new Room(code, "Test Room", 1, RoomType.QUIET, EIGHT, TWENTY_TWO);
    }

    private long storedVersion(Long id) {
        return jdbc.queryForObject("SELECT version FROM room WHERE id = ?", Long.class, id);
    }
}

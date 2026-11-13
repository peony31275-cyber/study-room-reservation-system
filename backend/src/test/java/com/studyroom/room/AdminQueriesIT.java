package com.studyroom.room;

import static org.assertj.core.api.Assertions.assertThat;

import com.studyroom.security.CurrentUser;
import com.studyroom.support.SqlStatementRecorder;
import com.studyroom.support.TestcontainersConfiguration;
import com.studyroom.user.Role;
import com.studyroom.user.TestUsers;
import java.time.LocalTime;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;

/**
 * The SQL behind room management, as Hibernate sends it ({@link SqlStatementRecorder}): a fixed
 * number of reads per operation, however many rooms, amenities or seats are involved (no N+1);
 * writes only for what changed; and the version checked in every {@code UPDATE}.
 *
 * <p>The service is called directly on the test thread, as an administrator, so a recording holds
 * exactly its statements. Same context and fixture ({@link TestRooms}) as the other room tests.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({TestcontainersConfiguration.class, TestUsers.class, TestRooms.class, SqlStatementRecorder.Registration.class})
class AdminQueriesIT {

    private static final CurrentUser ADMIN = new CurrentUser(1, Role.ADMIN);
    private static final RoomSort BY_CODE = RoomSort.parse("code");

    @Autowired
    private RoomAdministrationService service;

    @Autowired
    private TestRooms testRooms;

    @Autowired
    private JdbcTemplate jdbc;

    private Map<String, Long> ids;

    @BeforeEach
    void startFromTheFixtureAsAnAdministrator() {
        ids = testRooms.reset();
        SecurityContextHolder.getContext().setAuthentication(UsernamePasswordAuthenticationToken.authenticated(
                "admin", null, List.of(new SimpleGrantedAuthority("ROLE_ADMIN"))));
    }

    @AfterEach
    void clearSecurityContext() {
        SecurityContextHolder.clearContext();
    }

    // ---- Reading ----

    @ParameterizedTest(name = "{0} rooms per page")
    @ValueSource(ints = {1, 3, 8})
    void theListIsFourQueriesWhateverThePageSize(int size) {
        List<String> statements = SqlStatementRecorder.record(() ->
                service.search(RoomSearchCriteria.ANY, null, 0, size, BY_CODE));

        assertThat(statements).hasSize(4);
        assertThat(statements.get(0)).as("the page of rooms, of any status")
                .contains("from room ", "order by ", "offset ? rows fetch first ? rows only")
                .doesNotContain(" join ", " where ");
        assertThat(statements.get(1)).as("the total").startsWith("select count(").doesNotContain(" where ");
        assertThat(statements.get(2)).as("the page's amenities, in one query").contains("room_amenity", " in (");
        assertThat(statements.get(3)).as("the page's seat counts, total and active, in one query")
                .contains("from seat ", " in (", "count(", "case when", "group by");
    }

    @Test
    void aPageThatShowsItsTotalNeedsNoCount() {
        List<String> statements = SqlStatementRecorder.record(() ->
                service.search(RoomSearchCriteria.ANY, null, 0, 50, BY_CODE));

        assertThat(statements).hasSize(3).noneMatch(sql -> sql.startsWith("select count("));
    }

    @Test
    void theStatusFilterIsAPredicateOfThePageQuery() {
        List<String> statements = SqlStatementRecorder.record(() ->
                service.search(RoomSearchCriteria.ANY, false, 0, 50, BY_CODE));

        assertThat(statements.getFirst()).contains(" where ", "active");
    }

    @Test
    void theDetailsAreTwoQueriesHoweverManySeats() {
        List<String> statements = SqlStatementRecorder.record(() -> service.getRoom(ids.get("X-201"))); // 20 seats

        assertThat(statements).hasSize(2);
        assertThat(statements.get(0)).as("the room with its amenities").contains("from room ", "left join room_amenity ");
        assertThat(statements.get(1)).as("all its seats").contains("from seat ", "room_id=?");
    }

    // ---- Writing ----

    @Test
    void creatingARoomIsOneInsertPlusOnePerAmenity() {
        CreateRoomRequest request = new CreateRoomRequest("N-1", "New Room", 1, RoomType.GROUP, null,
                new OpeningHours(LocalTime.of(8, 0), LocalTime.of(20, 0)), Set.of(Amenity.WHITEBOARD, Amenity.MONITOR), null);

        List<String> statements = SqlStatementRecorder.record(() -> service.createRoom(request, ADMIN));

        assertThat(statements).hasSize(3);
        assertThat(statements.get(0)).startsWith("insert into room ");
        assertThat(statements.subList(1, 3)).allMatch(sql -> sql.startsWith("insert into room_amenity "));
    }

    @Test
    void aChangeIsOneReadOneVersionCheckedUpdateAndOneReadOfTheSeats() {
        UpdateRoomRequest change = new UpdateRoomRequest(null, "Renamed", 3, null, null, null, null, 0L, null);

        List<String> statements = SqlStatementRecorder.record(() -> service.updateRoom(ids.get("X-201"), change, ADMIN));

        assertThat(statements).hasSize(3);
        assertThat(statements.get(0)).contains("from room ", "left join room_amenity ");
        assertThat(statements.get(1)).startsWith("update room ").endsWith("where id=? and version=?");
        assertThat(statements.get(2)).contains("from seat ");
    }

    @Test
    void changedAmenitiesAreWrittenOnlyWhereTheyDiffer() {
        // G-101 has WHITEBOARD, PROJECTOR and DISPLAY_SCREEN: two to remove, one to add, one to keep.
        UpdateRoomRequest change = new UpdateRoomRequest(null, null, null, null, null, null,
                Set.of(Amenity.WHITEBOARD, Amenity.MONITOR), 0L, null);

        List<String> statements = SqlStatementRecorder.record(() -> service.updateRoom(ids.get("G-101"), change, ADMIN));

        assertThat(statements).filteredOn(sql -> sql.startsWith("update room ")).as("the version still increments").hasSize(1);
        assertThat(statements).filteredOn(sql -> sql.startsWith("delete from room_amenity "))
                .hasSize(2).allMatch(sql -> sql.contains("amenity=?"));
        assertThat(statements).filteredOn(sql -> sql.startsWith("insert into room_amenity ")).hasSize(1);
        assertThat(jdbc.queryForList("SELECT amenity FROM room_amenity WHERE room_id = ? ORDER BY amenity", String.class,
                ids.get("G-101"))).containsExactly("MONITOR", "WHITEBOARD");
    }

    @Test
    void aChangeThatChangesNothingWritesNothing() {
        UpdateRoomRequest change = new UpdateRoomRequest(null, "Group Study", null, null, null, null,
                Set.of(Amenity.WHITEBOARD, Amenity.PROJECTOR, Amenity.DISPLAY_SCREEN), 0L, null);

        List<String> statements = SqlStatementRecorder.record(() -> service.updateRoom(ids.get("G-101"), change, ADMIN));

        assertThat(statements).hasSize(2).allMatch(sql -> sql.startsWith("select "));
    }

    @Test
    void newSeatsAreOneInsertEachAndNoQueryPerSeat() {
        CreateSeatsRequest request = new CreateSeatsRequest(IntStream.rangeClosed(1, 5)
                .mapToObj(number -> new CreateSeatsRequest.NewSeat("N" + number, null, null)).toList());

        List<String> statements = SqlStatementRecorder.record(() -> service.addSeats(ids.get("G-202"), request, ADMIN));

        assertThat(statements).hasSize(7);
        assertThat(statements.get(0)).as("the room").contains("from room ");
        assertThat(statements.get(1)).as("the labels already taken, in one query").contains("from seat ", " in (?,?,?,?,?)");
        assertThat(statements.subList(2, 7)).allMatch(sql -> sql.startsWith("insert into seat "));
    }

    @Test
    void aSeatChangeIsOneReadAndOneVersionCheckedUpdate() {
        long seatId = jdbc.queryForObject("SELECT id FROM seat WHERE room_id = ? AND label = 'A1'", Long.class, ids.get("G-101"));
        // A relabel and new features, the seat staying in service: no lock, no look at reservations.
        UpdateSeatRequest change = new UpdateSeatRequest("A9", false, true, null, 0L, null);

        List<String> statements = SqlStatementRecorder.record(() -> service.updateSeat(seatId, change, ADMIN));

        assertThat(statements).hasSize(2);
        assertThat(statements.get(0)).contains("from seat ").doesNotContainIgnoringCase("for no key update");
        assertThat(statements.get(1)).startsWith("update seat ").endsWith("where id=? and version=?");
    }

    @Test
    void aRetirementLocksTheSeatThenLooksForReservationsThenUpdatesItWithItsVersion() {
        long seatId = jdbc.queryForObject("SELECT id FROM seat WHERE room_id = ? AND label = 'A1'", Long.class, ids.get("G-101"));
        UpdateSeatRequest change = new UpdateSeatRequest("A9", null, null, false, 0L, null);

        List<String> statements = SqlStatementRecorder.record(() -> service.updateSeat(seatId, change, ADMIN)).stream()
                .map(String::strip).toList();

        // Lock first, then look: a booking must lock the same row before it inserts (docs/architecture.md, 7.8).
        assertThat(statements).hasSize(3);
        assertThat(statements.get(0)).isEqualTo("SELECT * FROM seat WHERE id = ? FOR NO KEY UPDATE");
        assertThat(statements.get(1)).startsWith("SELECT EXISTS").contains("FROM reservation", "seat_id = ?");
        assertThat(statements.get(2)).startsWith("update seat ").endsWith("where id=? and version=?");
    }

    @Test
    void aRoomDeactivationLocksTheRoomThenLooksForReservationsThenUpdatesItWithItsVersion() {
        UpdateRoomStatusRequest deactivation = new UpdateRoomStatusRequest(false, 0L);

        List<String> statements = SqlStatementRecorder.record(() ->
                service.changeRoomStatus(ids.get("G-101"), deactivation, ADMIN)).stream().map(String::strip).toList();

        assertThat(statements).hasSize(5);
        assertThat(statements.get(0)).isEqualTo("SELECT * FROM room WHERE id = ? FOR NO KEY UPDATE");
        assertThat(statements.get(1)).startsWith("SELECT EXISTS").contains("FROM reservation", "room_id = ?");
        assertThat(statements.get(2)).startsWith("update room ").endsWith("where id=? and version=?");
        assertThat(statements.subList(3, 5)).as("the response: the room's seats and amenities, one query each")
                .anySatisfy(sql -> assertThat(sql).contains("from seat "))
                .anySatisfy(sql -> assertThat(sql).contains("room_amenity"));
    }

    @Test
    void anOpeningHoursChangeLocksTheRoomThenCountsTheReservationsItWouldLeaveOutThenUpdatesItWithItsVersion() {
        // G-101 is open 08:00 to 22:00.
        UpdateRoomRequest change = new UpdateRoomRequest(null, null, null, null, null,
                new OpeningHours(LocalTime.of(9, 0), LocalTime.of(20, 0)), null, 0L, null);

        List<String> statements = SqlStatementRecorder.record(() -> service.updateRoom(ids.get("G-101"), change, ADMIN))
                .stream().map(String::strip).toList();

        // Lock first, then look: a booking must lock the same row before it inserts (docs/architecture.md, 7.10).
        assertThat(statements).hasSize(5);
        assertThat(statements.get(0)).isEqualTo("SELECT * FROM room WHERE id = ? FOR NO KEY UPDATE");
        assertThat(statements.get(1)).as("one count over the room's seats, in the library's local time")
                .startsWith("SELECT count(*) FROM reservation").contains("room_id = ?", "AT TIME ZONE ?");
        assertThat(statements.get(2)).startsWith("update room ").endsWith("where id=? and version=?");
        assertThat(statements.subList(3, 5)).as("the response: the room's seats and amenities, one query each")
                .anySatisfy(sql -> assertThat(sql).contains("from seat "))
                .anySatisfy(sql -> assertThat(sql).contains("room_amenity"));
    }

    @Test
    void openingHoursSentUnchangedAreNotCheckedAgainstReservationsAndWriteNothing() {
        UpdateRoomRequest sameHours = new UpdateRoomRequest(null, null, null, null, null,
                new OpeningHours(LocalTime.of(8, 0), LocalTime.of(22, 0)), null, 0L, null);

        List<String> statements = SqlStatementRecorder.record(() -> service.updateRoom(ids.get("G-101"), sameHours, ADMIN));

        assertThat(statements.getFirst()).containsIgnoringCase("for no key update");
        assertThat(statements).noneMatch(sql -> sql.contains("reservation")).allMatch(sql -> sql.startsWith("SELECT")
                || sql.startsWith("select"));
    }

    @Test
    void activatingARoomTakesNoLockAndLooksAtNoReservation() {
        UpdateRoomStatusRequest activation = new UpdateRoomStatusRequest(true, 0L);

        List<String> statements = SqlStatementRecorder.record(() -> service.changeRoomStatus(ids.get("X-201"), activation, ADMIN));

        assertThat(statements).noneMatch(sql -> sql.toLowerCase(Locale.ROOT).contains("for no key update"))
                .noneMatch(sql -> sql.contains("reservation"));
    }
}

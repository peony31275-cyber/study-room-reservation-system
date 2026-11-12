package com.studyroom.room;

import static org.assertj.core.api.Assertions.assertThat;

import com.jayway.jsonpath.DocumentContext;
import com.studyroom.security.TokenService;
import com.studyroom.support.ApiClient;
import com.studyroom.support.ApiClient.Reply;
import com.studyroom.support.SqlStatementRecorder;
import com.studyroom.support.TestcontainersConfiguration;
import com.studyroom.user.TestUsers;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Seat management over real HTTP, against PostgreSQL holding the {@link TestRooms} fixture: batches
 * of new seats, created entirely or not at all, also when the database rejects one of them halfway
 * through; unique labels; relabeling, features, retiring and restoring seats; and that a seat never
 * changes rooms. Every write is checked in the database, and its effect on the student API.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({TestcontainersConfiguration.class, TestUsers.class, TestRooms.class, SqlStatementRecorder.Registration.class})
class AdminSeatManagementIT {

    private static final String ADMIN_ROOMS = "/api/v1/admin/rooms";
    private static final String ADMIN_SEATS = "/api/v1/admin/seats";

    @LocalServerPort
    private int port;

    @Autowired
    private TestRooms testRooms;

    @Autowired
    private TestUsers testUsers;

    @Autowired
    private TokenService tokens;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private DataSource dataSource;

    private ApiClient api;
    private Map<String, Long> ids;
    private String admin;
    private String student;

    @BeforeEach
    void startFromTheFixture() {
        api = new ApiClient(port);
        ids = testRooms.reset();
        admin = ApiClient.tokenFor(tokens, testUsers.admin());
        student = ApiClient.tokenFor(tokens, testUsers.student());
    }

    // ---- Adding seats ----

    @Test
    void newSeatsAreCreatedInServiceAndStudentsSeeThem() {
        long roomId = ids.get("G-202"); // three seats, all retired

        DocumentContext created = addSeats(roomId, List.of(
                Map.of("label", " c1 ", "hasPowerOutlet", true),
                Map.of("label", "C2", "nearWindow", true),
                Map.of("label", "c10"))).expect(201);

        assertThat(created.read("$[*].label", List.class)).as("in the request's order").containsExactly("C1", "C2", "C10");
        assertThat(created.read("$[*].roomId", List.class)).containsOnly((int) roomId);
        assertThat(created.read("$[*].active", List.class)).containsOnly(true);
        assertThat(created.read("$[*].version", List.class)).containsOnly(0);
        assertThat(created.read("$[0].hasPowerOutlet", Boolean.class)).isTrue();
        assertThat(created.read("$[0].nearWindow", Boolean.class)).isFalse();
        assertThat(created.read("$[1].nearWindow", Boolean.class)).isTrue();
        List<Long> newIds = created.<List<Number>>read("$[*].id").stream().map(Number::longValue).toList();
        assertThat(jdbc.queryForList("SELECT label FROM seat WHERE id IN (?, ?, ?) ORDER BY id", String.class,
                newIds.get(0), newIds.get(1), newIds.get(2))).containsExactly("C1", "C2", "C10");

        DocumentContext room = api.get(ADMIN_ROOMS + "/" + roomId, admin).expect(200);
        assertThat(room.read("$.totalSeats", Integer.class)).isEqualTo(6);
        assertThat(room.read("$.activeSeats", Integer.class)).isEqualTo(3);
        assertThat(api.get("/api/v1/rooms/" + roomId + "/seats", student).expect(200).read("$[*].label", List.class))
                .containsExactly("C1", "C2", "C10");
        assertThat(api.get("/api/v1/rooms/" + roomId, student).expect(200).read("$.activeSeats", Integer.class))
                .isEqualTo(3);
    }

    @Test
    void seatsCanBeAddedToAnInactiveRoomWithoutShowingIt() {
        long roomId = ids.get("X-201");

        addSeats(roomId, List.of(Map.of("label", "PC21"))).expect(201);

        assertThat(seatCount(roomId)).isEqualTo(21);
        api.get("/api/v1/rooms/" + roomId + "/seats", student).problem(404, "RESOURCE_NOT_FOUND");
    }

    @Test
    void aLabelTakenInTheRoomRejectsTheWholeBatchAndNamesTheLabels() {
        long roomId = ids.get("Q-201"); // A1 to A6 and B1 to B4 in service, B5 and B6 retired

        DocumentContext problem = addSeats(roomId, List.of(Map.of("label", "C1"), Map.of("label", "b6"),
                Map.of("label", "C2"), Map.of("label", "A2"))).problem(409, "DUPLICATE_SEAT_LABEL");

        assertThat(problem.read("$.detail", String.class)).isEqualTo("Room " + roomId + " already has seats labeled A2, B6. "
                + "Labels are unique within a room, retired seats included. No seat was created.");
        assertThat(seatCount(roomId)).isEqualTo(12);
        assertThat(labels(roomId)).doesNotContain("C1", "C2");
    }

    @Test
    void theSameLabelInAnotherRoomIsFine() {
        addSeats(ids.get("G-101"), List.of(Map.of("label", "A12"))).expect(201);

        assertThat(labels(ids.get("G-101"))).contains("A12");
        assertThat(labels(ids.get("Q-101"))).contains("A12");
    }

    @Test
    void aLabelRepeatedInTheRequestRejectsTheWholeBatch() {
        long roomId = ids.get("G-101");

        DocumentContext problem = addSeats(roomId, List.of(Map.of("label", "D1"), Map.of("label", "D2"), Map.of("label", "d1")))
                .problem(400, "VALIDATION_FAILED");

        assertThat(problem.read("$.fieldErrors", List.class))
                .containsExactly(Map.of("field", "seats[2].label", "message", "repeats the label of seats[0]"));
        assertThat(seatCount(roomId)).isEqualTo(6);
    }

    /**
     * The up-front check can't see a seat another transaction is still inserting. Here that other
     * transaction holds an uncommitted R3: the batch passes the check, inserts R1 and R2, and waits on
     * R3 until the other transaction commits. Then the unique constraint rejects R3, and the
     * rollback takes R1 and R2 with it.
     */
    @Test
    @Timeout(30)
    void aBatchThatTheDatabaseRejectsHalfwayLeavesNoSeatBehind() throws Exception {
        long roomId = ids.get("G-201");
        CompletableFuture<Reply> batch;
        try (Connection competitor = dataSource.getConnection()) {
            competitor.setAutoCommit(false);
            try (PreparedStatement insert = competitor.prepareStatement("INSERT INTO seat (room_id, label, has_power_outlet, "
                    + "near_window, active, created_at, updated_at, version) VALUES (?, 'R3', false, false, true, now(), now(), 0)")) {
                insert.setLong(1, roomId);
                insert.executeUpdate();
            }

            batch = CompletableFuture.supplyAsync(() -> addSeats(roomId,
                    List.of(Map.of("label", "R1"), Map.of("label", "R2"), Map.of("label", "R3"), Map.of("label", "R4"))));
            awaitInsertBlockedOnALock();
            competitor.commit();
        }

        Reply reply = batch.get(20, TimeUnit.SECONDS);
        DocumentContext problem = reply.problem(409, "DUPLICATE_SEAT_LABEL");
        assertThat(problem.read("$.detail", String.class)).isEqualTo("This room already has a seat with this label.");
        assertThat(labels(roomId)).as("R1 and R2 were rolled back with R3; R4 was never inserted")
                .containsExactly("A1", "A2", "A3", "A4", "A5", "A6", "A7", "A8", "R3");
    }

    @Test
    void anUnknownRoomGetsNoSeats() {
        addSeats(999_999, List.of(Map.of("label", "A1"))).problem(404, "RESOURCE_NOT_FOUND");
    }

    // ---- Changing seats ----

    @Test
    void aSeatCanBeRelabeled() {
        long seatId = seatId("G-101", "A1");

        DocumentContext changed = api.patch(ADMIN_SEATS + "/" + seatId, admin, Map.of("label", " a7 ", "version", 0)).expect(200);

        assertThat(changed.read("$.label", String.class)).isEqualTo("A7");
        assertThat(changed.read("$.version", Integer.class)).isEqualTo(1);
        assertThat(seatRow(seatId)).containsEntry("label", "A7").containsEntry("version", 1L);
    }

    @Test
    void aLabelTakenInTheRoomCantBeGivenToAnotherSeatEvenByARetiredOne() {
        long seatId = seatId("Q-201", "A1");

        api.patch(ADMIN_SEATS + "/" + seatId, admin, Map.of("label", "A2", "version", 0)).problem(409, "DUPLICATE_SEAT_LABEL");
        api.patch(ADMIN_SEATS + "/" + seatId, admin, Map.of("label", "B6", "active", false, "version", 0))
                .problem(409, "DUPLICATE_SEAT_LABEL");

        assertThat(seatRow(seatId)).containsEntry("label", "A1").containsEntry("active", true).containsEntry("version", 0L);
    }

    @Test
    void featuresCanChangeOneAtATime() {
        long seatId = seatId("G-101", "A1"); // power outlet and window

        api.patch(ADMIN_SEATS + "/" + seatId, admin, Map.of("hasPowerOutlet", false, "version", 0)).expect(200);
        assertThat(seatRow(seatId)).containsEntry("has_power_outlet", false).containsEntry("near_window", true);

        api.patch(ADMIN_SEATS + "/" + seatId, admin, Map.of("nearWindow", false, "version", 1)).expect(200);
        assertThat(seatRow(seatId)).containsEntry("has_power_outlet", false).containsEntry("near_window", false)
                .containsEntry("version", 2L);
    }

    @Test
    void aRetiredSeatLeavesStudentBrowsingAndCanReturn() {
        long roomId = ids.get("Q-301");
        long seatId = seatId("Q-301", "A2");

        DocumentContext retired = api.patch(ADMIN_SEATS + "/" + seatId, admin, Map.of("active", false, "version", 0)).expect(200);

        assertThat(retired.read("$.active", Boolean.class)).isFalse();
        assertThat(api.get("/api/v1/rooms/" + roomId + "/seats", student).expect(200).read("$[*].label", List.class))
                .containsExactly("A1", "A3", "A4");
        assertThat(api.get("/api/v1/rooms/" + roomId, student).expect(200).read("$.activeSeats", Integer.class)).isEqualTo(3);
        assertThat(api.get(ADMIN_ROOMS + "/" + roomId, admin).expect(200).read("$.seats[*].label", List.class))
                .as("administrators still see it").containsExactly("A1", "A2", "A3", "A4");

        api.patch(ADMIN_SEATS + "/" + seatId, admin, Map.of("active", true, "version", 1)).expect(200);

        assertThat(api.get("/api/v1/rooms/" + roomId + "/seats", student).expect(200).read("$[*].label", List.class))
                .containsExactly("A1", "A2", "A3", "A4");
    }

    @Test
    void aBatchWithAnUnknownMemberInOneSeatCreatesNoSeatAtAll() {
        long roomId = ids.get("G-101");

        DocumentContext problem = addSeats(roomId, List.of(Map.of("label", "D1"), Map.of("label", "D2", "hasOutlet", true)))
                .problem(400, "MALFORMED_REQUEST");

        assertThat(problem.read("$.detail", String.class)).isEqualTo("Field 'seats[1].hasOutlet' isn't recognized.");
        assertThat(seatCount(roomId)).isEqualTo(6);
    }

    @Test
    void aSeatChangeWithAMisspelledMemberChangesNothing() {
        long seatId = seatId("G-101", "A1");
        Map<String, Object> before = seatRow(seatId);

        DocumentContext problem = api.patch(ADMIN_SEATS + "/" + seatId, admin, Map.of("lable", "A9", "active", false, "version", 0))
                .problem(400, "MALFORMED_REQUEST");

        assertThat(problem.read("$.detail", String.class)).isEqualTo("Field 'lable' isn't recognized.");
        assertThat(seatRow(seatId)).as("not even the valid member was applied").isEqualTo(before);
    }

    @Test
    void aSeatNeverMovesToAnotherRoom() {
        long seatId = seatId("G-101", "A1");
        long otherRoom = ids.get("G-201");

        api.patch(ADMIN_SEATS + "/" + seatId, admin, Map.of("roomId", otherRoom, "label", "A9", "version", 0))
                .problem(400, "VALIDATION_FAILED");

        assertThat(seatRow(seatId)).containsEntry("room_id", ids.get("G-101")).containsEntry("label", "A1")
                .containsEntry("version", 0L);
    }

    @Test
    void aChangeToTheValuesTheSeatAlreadyHasWritesNothing() {
        long seatId = seatId("G-101", "A1");
        Instant updatedBefore = seatUpdatedAt(seatId);

        DocumentContext unchanged = api.patch(ADMIN_SEATS + "/" + seatId, admin, Map.of("label", "a1", "hasPowerOutlet", true,
                "nearWindow", true, "active", true, "version", 0)).expect(200);

        assertThat(unchanged.read("$.version", Integer.class)).isZero();
        assertThat(seatRow(seatId)).containsEntry("version", 0L);
        assertThat(seatUpdatedAt(seatId)).isEqualTo(updatedBefore);
    }

    @Test
    void anUnknownSeatIs404() {
        DocumentContext problem = api.patch(ADMIN_SEATS + "/999999", admin, Map.of("active", false, "version", 0))
                .problem(404, "RESOURCE_NOT_FOUND");

        assertThat(problem.read("$.detail", String.class)).isEqualTo("Seat 999999 was not found.");
    }

    // ---- Helpers ----

    private Reply addSeats(long roomId, List<Map<String, Object>> seats) {
        return api.post(ADMIN_ROOMS + "/" + roomId + "/seats", admin, Map.of("seats", seats));
    }

    /** Waits until a session of this database waits on a lock while inserting a seat. */
    private void awaitInsertBlockedOnALock() throws InterruptedException {
        Instant deadline = Instant.now().plus(Duration.ofSeconds(15));
        while (Instant.now().isBefore(deadline)) {
            Integer waiting = jdbc.queryForObject("SELECT count(*) FROM pg_stat_activity WHERE datname = current_database() "
                    + "AND wait_event_type = 'Lock' AND query ILIKE 'insert into seat%'", Integer.class);
            if (waiting != null && waiting > 0) {
                return;
            }
            Thread.sleep(20);
        }
        throw new AssertionError("The batch never waited for the competing insert");
    }

    private long seatId(String roomCode, String label) {
        return jdbc.queryForObject("SELECT id FROM seat WHERE room_id = ? AND label = ?", Long.class, ids.get(roomCode), label);
    }

    private Map<String, Object> seatRow(long seatId) {
        return jdbc.queryForMap("SELECT room_id, label, has_power_outlet, near_window, active, version FROM seat WHERE id = ?",
                seatId);
    }

    private Instant seatUpdatedAt(long seatId) {
        return jdbc.queryForObject("SELECT updated_at FROM seat WHERE id = ?", java.sql.Timestamp.class, seatId).toInstant();
    }

    private int seatCount(long roomId) {
        return jdbc.queryForObject("SELECT count(*) FROM seat WHERE room_id = ?", Integer.class, roomId);
    }

    /** The room's labels in natural order. */
    private List<String> labels(long roomId) {
        return jdbc.queryForList("SELECT label FROM seat WHERE room_id = ?", String.class, roomId).stream()
                .sorted(SeatLabels.NATURAL_ORDER).toList();
    }
}

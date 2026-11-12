package com.studyroom.room;

import static org.assertj.core.api.Assertions.assertThat;

import com.jayway.jsonpath.DocumentContext;
import com.studyroom.security.TokenService;
import com.studyroom.support.ApiClient;
import com.studyroom.support.ApiClient.Reply;
import com.studyroom.support.SqlStatementRecorder;
import com.studyroom.support.TestcontainersConfiguration;
import com.studyroom.user.TestUsers;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Room management over real HTTP, against PostgreSQL holding the {@link TestRooms} fixture: the
 * administrators' list and details with inactive rooms, creating, changing, deactivating and
 * reactivating rooms, duplicate codes, and that nothing is ever deleted. Every write is checked in
 * the database too, and its effect on the student browsing API.
 *
 * <p>Same context, and so the same database, as the other room tests; every test starts from the
 * fixture.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({TestcontainersConfiguration.class, TestUsers.class, TestRooms.class, SqlStatementRecorder.Registration.class})
class AdminRoomManagementIT {

    private static final String ADMIN_ROOMS = "/api/v1/admin/rooms";
    private static final List<String> ALL_BY_CODE =
            List.of("C-101", "G-101", "G-201", "G-202", "Q-101", "Q-201", "Q-301", "X-201");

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

    // ---- The administrators' list ----

    @Test
    void theListHasEveryRoomTheInactiveOneIncluded() {
        DocumentContext page = api.get(ADMIN_ROOMS, admin).expect(200);

        assertThat(codes(page)).containsExactlyElementsOf(ALL_BY_CODE);
        assertThat(page.read("$.totalElements", Integer.class)).isEqualTo(8);
        Map<String, Object> closed = new HashMap<>(listed(page, "X-201"));
        assertThat(Instant.parse((String) closed.remove("updatedAt"))).isEqualTo(updatedAt("X-201"));
        assertThat(closed).isEqualTo(Map.ofEntries(
                Map.entry("id", ids.get("X-201").intValue()),
                Map.entry("code", "X-201"),
                Map.entry("name", "Closed Room"),
                Map.entry("floor", 2),
                Map.entry("roomType", "QUIET"),
                Map.entry("openingHours", Map.of("opensAt", "08:00:00", "closesAt", "22:00:00")),
                Map.entry("amenities", List.of("WHITEBOARD", "PROJECTOR")),
                Map.entry("active", false),
                Map.entry("totalSeats", 20),
                Map.entry("activeSeats", 20),
                Map.entry("version", 0)));
        assertThat(listed(page, "Q-201")).containsEntry("totalSeats", 12).containsEntry("activeSeats", 10);
        assertThat(listed(page, "G-202")).containsEntry("totalSeats", 3).containsEntry("activeSeats", 0);
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '|', value = {
            "active=false|X-201",
            "active=true|C-101,G-101,G-201,G-202,Q-101,Q-201,Q-301",
            "floor=2&amenity=PROJECTOR|G-202,X-201",
            "type=QUIET|Q-101,Q-201,Q-301,X-201",
            "minSeats=20|X-201",
            "minSeats=20&active=true|",
            "active=false&type=GROUP|"})
    void theStatusFilterCombinesWithTheBrowsingFilters(String query, String expectedCodes) {
        DocumentContext page = api.get(ADMIN_ROOMS + "?" + query, admin).expect(200);

        List<String> expected = expectedCodes == null ? List.of() : List.of(expectedCodes.split(","));
        assertThat(codes(page)).containsExactlyElementsOf(expected);
        assertThat(page.read("$.totalElements", Integer.class)).isEqualTo(expected.size());
    }

    @Test
    void theListIsPagedWithTotalsThatCountInactiveRooms() {
        assertPage(api.get(ADMIN_ROOMS + "?size=3", admin).expect(200), List.of("C-101", "G-101", "G-201"), 0, 8, 3);
        assertPage(api.get(ADMIN_ROOMS + "?size=3&page=1", admin).expect(200), List.of("G-202", "Q-101", "Q-201"), 1, 8, 3);
        assertPage(api.get(ADMIN_ROOMS + "?size=3&page=2", admin).expect(200), List.of("Q-301", "X-201"), 2, 8, 3);
        assertPage(api.get(ADMIN_ROOMS + "?size=3&page=3", admin).expect(200), List.of(), 3, 8, 3);
    }

    @Test
    void theListIsSortedLikeTheBrowsingSearchWithTiesBrokenById() {
        // Ids follow the fixture's creation order: Q-201, Q-101, Q-301, G-201, G-101, G-202, C-101, X-201.
        assertThat(codes(api.get(ADMIN_ROOMS + "?sort=floor,desc", admin).expect(200)))
                .containsExactly("Q-301", "Q-201", "G-201", "G-202", "X-201", "Q-101", "G-101", "C-101");
        assertThat(codes(api.get(ADMIN_ROOMS + "?sort=name", admin).expect(200)))
                .containsExactly("Q-101", "X-201", "C-101", "G-201", "G-101", "G-202", "Q-201", "Q-301");
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '|', value = {"size=51|VALIDATION_FAILED", "page=-1|VALIDATION_FAILED",
            "sort=version|VALIDATION_FAILED", "active=sometimes|INVALID_PARAMETER"})
    void invalidListParametersAreRejected(String query, String code) {
        api.get(ADMIN_ROOMS + "?" + query, admin).problem(400, code);
    }

    // ---- Details ----

    @Test
    void anAdministratorSeesAnInactiveRoomInFullWhileStudentsGet404() {
        long id = ids.get("X-201");

        DocumentContext room = api.get(ADMIN_ROOMS + "/" + id, admin).expect(200);

        assertThat(room.read("$.active", Boolean.class)).isFalse();
        assertThat(room.read("$.description", String.class)).isEqualTo("No longer in use.");
        assertThat(room.read("$.totalSeats", Integer.class)).isEqualTo(20);
        assertThat(room.read("$.seats[*].label", List.class)).hasSize(20).startsWith("PC01", "PC02").endsWith("PC20");
        assertThat(room.read("$.seats[*].roomId", List.class)).containsOnly((int) id);
        assertThat(room.read("$.seats[*].version", List.class)).containsOnly(0);
        assertThat(Instant.parse(room.read("$.createdAt", String.class))).isEqualTo(timestamp("created_at", id));
        api.get("/api/v1/rooms/" + id, student).problem(404, "RESOURCE_NOT_FOUND");
    }

    @Test
    void theDetailsListEverySeatInNaturalOrderRetiredOnesIncluded() {
        DocumentContext loft = api.get(ADMIN_ROOMS + "/" + ids.get("Q-201"), admin).expect(200);
        assertThat(loft.read("$.seats[*].label", List.class))
                .containsExactly("A1", "A2", "A3", "A4", "A5", "A6", "B1", "B2", "B3", "B4", "B5", "B6");
        assertThat(loft.read("$.seats[?(@.active == false)].label", List.class)).containsExactly("B5", "B6");
        assertThat(loft.read("$.totalSeats", Integer.class)).isEqualTo(12);
        assertThat(loft.read("$.activeSeats", Integer.class)).isEqualTo(10);

        DocumentContext atrium = api.get(ADMIN_ROOMS + "/" + ids.get("Q-101"), admin).expect(200);
        assertThat(atrium.read("$.seats[*].label", List.class)).containsExactly(
                "A1", "A2", "A3", "A4", "A5", "A6", "A7", "A8", "A9", "A10", "A11", "A12");
    }

    @Test
    void anUnknownRoomIs404() {
        api.get(ADMIN_ROOMS + "/999999", admin).problem(404, "RESOURCE_NOT_FOUND");
    }

    // ---- Creating rooms ----

    @Test
    void aCreatedRoomIsStoredNormalizedAndStudentsCanFindIt() {
        Reply reply = api.post(ADMIN_ROOMS, admin, Map.of(
                "code", " l3-q05 ",
                "name", "  Rooftop Reading Room ",
                "floor", 3,
                "roomType", "QUIET",
                "description", "Desks under the skylights.",
                "openingHours", Map.of("opensAt", "07:30", "closesAt", "23:00"),
                "amenities", List.of("WHITEBOARD", "DISPLAY_SCREEN")));

        DocumentContext created = reply.expect(201);
        long id = created.read("$.id", Long.class);
        assertThat(reply.headers().firstValue("Location")).hasValue("http://localhost:" + port + ADMIN_ROOMS + "/" + id);
        assertThat(created.read("$.code", String.class)).isEqualTo("L3-Q05");
        assertThat(created.read("$.name", String.class)).isEqualTo("Rooftop Reading Room");
        assertThat(created.read("$.active", Boolean.class)).isTrue();
        assertThat(created.read("$.version", Integer.class)).isZero();
        assertThat(created.read("$.seats", List.class)).isEmpty();
        assertThat(created.<Map<String, Object>>read("$.openingHours"))
                .isEqualTo(Map.of("opensAt", "07:30:00", "closesAt", "23:00:00"));
        assertThat(roomRow(id)).isEqualTo(Map.of("code", "L3-Q05", "name", "Rooftop Reading Room", "floor", 3,
                "room_type", "QUIET", "description", "Desks under the skylights.", "opens_at", "07:30:00",
                "closes_at", "23:00:00", "active", true, "version", 0L));
        assertThat(amenities(id)).containsExactly("DISPLAY_SCREEN", "WHITEBOARD");
        assertThat(api.get(ADMIN_ROOMS + "/" + id, admin).object()).isEqualTo(created.read("$"));
        assertThat(codes(api.get("/api/v1/rooms?floor=3", student).expect(200))).containsExactly("L3-Q05", "Q-301");
    }

    @Test
    void aRoomCreatedInactiveStaysHiddenFromStudentsUntilItIsActivated() {
        long id = api.post(ADMIN_ROOMS, admin, newRoom("L1-G09", false)).expect(201).read("$.id", Long.class);
        api.post(ADMIN_ROOMS + "/" + id + "/seats", admin, Map.of("seats", List.of(Map.of("label", "A1"))))
                .expect(201);

        assertThat(codes(api.get("/api/v1/rooms?size=50", student).expect(200))).doesNotContain("L1-G09");
        api.get("/api/v1/rooms/" + id + "/seats", student).problem(404, "RESOURCE_NOT_FOUND");

        api.patch(ADMIN_ROOMS + "/" + id + "/status", admin, Map.of("active", true, "version", 0)).expect(200);

        assertThat(codes(api.get("/api/v1/rooms?size=50", student).expect(200))).contains("L1-G09");
        assertThat(api.get("/api/v1/rooms/" + id + "/seats", student).expect(200).read("$[*].label", List.class))
                .containsExactly("A1");
    }

    @Test
    void aDuplicateCodeIsAConflictInAnyCapitalizationAndLeavesNothingBehind() {
        int roomsBefore = count("room");
        int amenitiesBefore = count("room_amenity");

        DocumentContext problem = api.post(ADMIN_ROOMS, admin, newRoom(" q-101 ", true)).problem(409, "DUPLICATE_ROOM_CODE");

        assertThat(problem.read("$.detail", String.class)).isEqualTo("A room with this code already exists.");
        assertThat(count("room")).isEqualTo(roomsBefore);
        assertThat(count("room_amenity")).as("the new room's amenities were rolled back with it").isEqualTo(amenitiesBefore);
    }

    @Test
    void anInvalidRoomIsRejectedAndNothingIsStored() {
        int roomsBefore = count("room");

        api.post(ADMIN_ROOMS, admin, Map.of("code", "Q 9", "name", "Room", "floor", 1, "roomType", "QUIET",
                "openingHours", Map.of("opensAt", "22:00", "closesAt", "08:00"))).problem(400, "VALIDATION_FAILED");

        assertThat(count("room")).isEqualTo(roomsBefore);
    }

    // ---- Changing rooms ----

    @Test
    void everyFieldCanChangeAndTheRoomKeepsItsIdSeatsAndCreationTime() {
        long id = ids.get("G-101");
        Instant createdAt = timestamp("created_at", id);
        Instant updatedBefore = timestamp("updated_at", id);

        DocumentContext changed = api.patch(ADMIN_ROOMS + "/" + id, admin, Map.of(
                "code", "g-111",
                "name", "Group Study East",
                "floor", 4,
                "roomType", "COMPUTER",
                "description", "Now with screens.",
                "openingHours", Map.of("opensAt", "09:00", "closesAt", "20:30"),
                "amenities", List.of("MONITOR"),
                "version", 0)).expect(200);

        assertThat(changed.read("$.id", Long.class)).isEqualTo(id);
        assertThat(changed.read("$.version", Integer.class)).isEqualTo(1);
        assertThat(changed.read("$.amenities", List.class)).containsExactly("MONITOR");
        assertThat(roomRow(id)).isEqualTo(Map.of("code", "G-111", "name", "Group Study East", "floor", 4,
                "room_type", "COMPUTER", "description", "Now with screens.", "opens_at", "09:00:00",
                "closes_at", "20:30:00", "active", true, "version", 1L));
        assertThat(amenities(id)).containsExactly("MONITOR");
        assertThat(changed.read("$.seats[*].label", List.class)).containsExactly("A1", "A2", "A3", "A4", "A5", "A6");
        assertThat(timestamp("created_at", id)).isEqualTo(createdAt);
        assertThat(timestamp("updated_at", id)).isAfterOrEqualTo(updatedBefore)
                .isEqualTo(Instant.parse(changed.read("$.updatedAt", String.class)));
    }

    @Test
    void fieldsLeftOutKeepTheirValues() {
        long id = ids.get("Q-201");
        Map<String, Object> before = roomRow(id);

        api.patch(ADMIN_ROOMS + "/" + id, admin, Map.of("name", "Quiet Attic", "version", 0)).expect(200);

        Map<String, Object> expected = new HashMap<>(before);
        expected.put("name", "Quiet Attic");
        expected.put("version", 1L);
        assertThat(roomRow(id)).isEqualTo(expected);
        assertThat(amenities(id)).containsExactly("WHITEBOARD");
    }

    @Test
    void anEmptyDescriptionRemovesIt() {
        long id = ids.get("G-201");

        DocumentContext changed = api.patch(ADMIN_ROOMS + "/" + id, admin, Map.of("description", "", "version", 0)).expect(200);

        assertThat(changed.read("$.description", String.class)).isNull();
        assertThat(roomRow(id)).containsEntry("description", null);
    }

    @Test
    void aMisspelledMemberIsRefusedAndTheRoomStaysExactlyAsItWas() {
        long id = ids.get("Q-201");
        Map<String, Object> before = roomRow(id);
        List<String> amenitiesBefore = amenities(id);

        // Dropped silently, "nam" would leave the old name while the client believes it changed it.
        DocumentContext misspelled = api.patch(ADMIN_ROOMS + "/" + id, admin, Map.of("nam", "Quiet Attic", "version", 0))
                .problem(400, "MALFORMED_REQUEST");
        DocumentContext nested = api.patch(ADMIN_ROOMS + "/" + id, admin, Map.of(
                "openingHours", Map.of("opensAt", "07:00", "closesAt", "23:00", "timeZone", "UTC"),
                "amenities", List.of(), "version", 0)).problem(400, "MALFORMED_REQUEST");

        assertThat(misspelled.read("$.detail", String.class)).isEqualTo("Field 'nam' isn't recognized.");
        assertThat(nested.read("$.detail", String.class)).isEqualTo("Field 'openingHours.timeZone' isn't recognized.");
        assertThat(roomRow(id)).as("nothing changed, not even the version").isEqualTo(before);
        assertThat(amenities(id)).isEqualTo(amenitiesBefore);
    }

    @Test
    void amenitiesAreReplacedAsAWhole() {
        long id = ids.get("G-101");

        api.patch(ADMIN_ROOMS + "/" + id, admin, Map.of("amenities", List.of("MONITOR", "WHITEBOARD"), "version", 0))
                .expect(200);
        assertThat(amenities(id)).containsExactly("MONITOR", "WHITEBOARD");

        api.patch(ADMIN_ROOMS + "/" + id, admin, Map.of("amenities", List.of(), "version", 1)).expect(200);
        assertThat(amenities(id)).isEmpty();
        assertThat(roomRow(id)).containsEntry("version", 2L);
    }

    @Test
    void aChangeToTheValuesTheRoomAlreadyHasWritesNothing() {
        long id = ids.get("G-101");
        Instant updatedBefore = timestamp("updated_at", id);

        DocumentContext unchanged = api.patch(ADMIN_ROOMS + "/" + id, admin, Map.of("name", "Group Study",
                "amenities", List.of("PROJECTOR", "DISPLAY_SCREEN", "WHITEBOARD"), "version", 0)).expect(200);

        assertThat(unchanged.read("$.version", Integer.class)).isZero();
        assertThat(roomRow(id)).containsEntry("version", 0L);
        assertThat(timestamp("updated_at", id)).isEqualTo(updatedBefore);
    }

    @Test
    void takingAnotherRoomsCodeIsAConflictAndTheWholeChangeIsRolledBack() {
        long id = ids.get("G-101");
        Map<String, Object> before = roomRow(id);

        api.patch(ADMIN_ROOMS + "/" + id, admin, Map.of("code", "c-101", "name", "Renamed", "amenities", List.of(),
                "version", 0)).problem(409, "DUPLICATE_ROOM_CODE");

        assertThat(roomRow(id)).isEqualTo(before);
        assertThat(amenities(id)).containsExactly("DISPLAY_SCREEN", "PROJECTOR", "WHITEBOARD");
    }

    @Test
    void anUnknownRoomCantBeChanged() {
        api.patch(ADMIN_ROOMS + "/999999", admin, Map.of("name", "Ghost", "version", 0)).problem(404, "RESOURCE_NOT_FOUND");
        api.patch(ADMIN_ROOMS + "/999999/status", admin, Map.of("active", false, "version", 0))
                .problem(404, "RESOURCE_NOT_FOUND");
    }

    // ---- Deactivating and reactivating ----

    @Test
    void aDeactivatedRoomDisappearsForStudentsButNothingOfItIsLost() {
        long id = ids.get("Q-201");
        List<Map<String, Object>> seatsBefore = seatRows(id);

        DocumentContext deactivated = api.patch(ADMIN_ROOMS + "/" + id + "/status", admin,
                Map.of("active", false, "version", 0)).expect(200);

        assertThat(deactivated.read("$.active", Boolean.class)).isFalse();
        assertThat(deactivated.read("$.version", Integer.class)).isEqualTo(1);
        assertThat(codes(api.get("/api/v1/rooms?size=50", student).expect(200))).doesNotContain("Q-201");
        api.get("/api/v1/rooms/" + id, student).problem(404, "RESOURCE_NOT_FOUND");
        api.get("/api/v1/rooms/" + id + "/seats", student).problem(404, "RESOURCE_NOT_FOUND");
        assertThat(roomRow(id)).containsEntry("active", false);
        assertThat(seatRows(id)).as("every seat kept, each with its own status").isEqualTo(seatsBefore);
        assertThat(amenities(id)).containsExactly("WHITEBOARD");
        assertThat(api.get(ADMIN_ROOMS + "/" + id, admin).expect(200).read("$.totalSeats", Integer.class)).isEqualTo(12);
    }

    @Test
    void aReactivatedRoomComesBackExactlyAsItWas() {
        long id = ids.get("Q-201");
        Map<String, Object> roomBefore = api.get("/api/v1/rooms/" + id, student).object();
        List<Map<String, Object>> seatsBefore = api.get("/api/v1/rooms/" + id + "/seats", student).expect(200).read("$");

        api.patch(ADMIN_ROOMS + "/" + id + "/status", admin, Map.of("active", false, "version", 0)).expect(200);
        DocumentContext reactivated = api.patch(ADMIN_ROOMS + "/" + id + "/status", admin,
                Map.of("active", true, "version", 1)).expect(200);

        assertThat(reactivated.read("$.version", Integer.class)).isEqualTo(2);
        assertThat(api.get("/api/v1/rooms/" + id, student).object()).isEqualTo(roomBefore);
        assertThat(api.get("/api/v1/rooms/" + id + "/seats", student).expect(200).<List<Object>>read("$"))
                .isEqualTo(seatsBefore);
    }

    @Test
    void settingTheStatusARoomAlreadyHasWritesNothing() {
        long id = ids.get("Q-201");

        DocumentContext unchanged = api.patch(ADMIN_ROOMS + "/" + id + "/status", admin,
                Map.of("active", true, "version", 0)).expect(200);

        assertThat(unchanged.read("$.version", Integer.class)).isZero();
        assertThat(roomRow(id)).containsEntry("version", 0L);
    }

    // ---- Nothing is ever deleted ----

    @Test
    void roomsAndSeatsCantBeDeleted() {
        long roomId = ids.get("Q-301");
        long seatId = jdbc.queryForObject("SELECT min(id) FROM seat WHERE room_id = ?", Long.class, roomId);

        api.send("DELETE", ADMIN_ROOMS + "/" + roomId, admin, null).problem(405, "METHOD_NOT_ALLOWED");
        api.send("DELETE", "/api/v1/admin/seats/" + seatId, admin, null).problem(405, "METHOD_NOT_ALLOWED");

        assertThat(jdbc.queryForObject("SELECT count(*) FROM room WHERE id = ?", Integer.class, roomId)).isOne();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM seat WHERE id = ?", Integer.class, seatId)).isOne();
    }

    // ---- The student API follows ----

    @Test
    void studentBrowsingReflectsEveryChange() {
        long id = ids.get("Q-101");
        api.patch(ADMIN_ROOMS + "/" + id, admin, Map.of("name", "Atrium", "amenities", List.of("PROJECTOR"), "version", 0))
                .expect(200);
        for (String label : List.of("A10", "A11", "A12")) {
            long seatId = jdbc.queryForObject("SELECT id FROM seat WHERE room_id = ? AND label = ?", Long.class, id, label);
            api.patch("/api/v1/admin/seats/" + seatId, admin, Map.of("active", false, "version", 0)).expect(200);
        }

        DocumentContext details = api.get("/api/v1/rooms/" + id, student).expect(200);
        assertThat(details.read("$.name", String.class)).isEqualTo("Atrium");
        assertThat(details.read("$.amenities", List.class)).containsExactly("PROJECTOR");
        assertThat(details.read("$.activeSeats", Integer.class)).isEqualTo(9);
        assertThat(details.read("$.totalSeats", Integer.class)).isEqualTo(12);
        assertThat(codes(api.get("/api/v1/rooms?amenity=PROJECTOR", student).expect(200))).contains("Q-101");
        assertThat(codes(api.get("/api/v1/rooms?minSeats=10", student).expect(200))).doesNotContain("Q-101");
        assertThat(api.get("/api/v1/rooms/" + id + "/seats", student).expect(200).read("$[*].label", List.class))
                .containsExactly("A1", "A2", "A3", "A4", "A5", "A6", "A7", "A8", "A9");
    }

    // ---- Helpers ----

    private static Map<String, Object> newRoom(String code, boolean active) {
        return Map.of("code", code, "name", "New Room", "floor", 1, "roomType", "GROUP",
                "openingHours", Map.of("opensAt", "08:00", "closesAt", "20:00"),
                "amenities", List.of("WHITEBOARD"), "active", active);
    }

    private static List<String> codes(DocumentContext page) {
        return page.read("$.content[*].code");
    }

    private static Map<String, Object> listed(DocumentContext page, String code) {
        List<Map<String, Object>> matches = page.read("$.content[?(@.code == '" + code + "')]");
        assertThat(matches).as(code).hasSize(1);
        return matches.getFirst();
    }

    private static void assertPage(DocumentContext page, List<String> codes, int number, int totalElements, int totalPages) {
        assertThat(codes(page)).containsExactlyElementsOf(codes);
        assertThat(page.read("$.page", Integer.class)).isEqualTo(number);
        assertThat(page.read("$.totalElements", Integer.class)).isEqualTo(totalElements);
        assertThat(page.read("$.totalPages", Integer.class)).isEqualTo(totalPages);
    }

    private Map<String, Object> roomRow(long id) {
        return jdbc.queryForMap("""
                SELECT code, name, floor, room_type, description, opens_at::text AS opens_at,
                       closes_at::text AS closes_at, active, version
                FROM room WHERE id = ?""", id);
    }

    private List<Map<String, Object>> seatRows(long roomId) {
        return jdbc.queryForList("SELECT id, label, has_power_outlet, near_window, active, version FROM seat "
                + "WHERE room_id = ? ORDER BY id", roomId);
    }

    private List<String> amenities(long roomId) {
        return jdbc.queryForList("SELECT amenity FROM room_amenity WHERE room_id = ? ORDER BY amenity", String.class, roomId);
    }

    private Instant timestamp(String column, long roomId) {
        return jdbc.queryForObject("SELECT " + column + " FROM room WHERE id = ?", java.sql.Timestamp.class, roomId).toInstant();
    }

    private Instant updatedAt(String code) {
        return timestamp("updated_at", ids.get(code));
    }

    private int count(String table) {
        return jdbc.queryForObject("SELECT count(*) FROM " + table, Integer.class);
    }
}

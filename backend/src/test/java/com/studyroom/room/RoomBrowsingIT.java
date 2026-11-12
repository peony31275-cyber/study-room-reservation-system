package com.studyroom.room;

import static org.assertj.core.api.Assertions.assertThat;

import com.jayway.jsonpath.DocumentContext;
import com.jayway.jsonpath.JsonPath;
import com.studyroom.security.TokenService;
import com.studyroom.support.SqlStatementRecorder;
import com.studyroom.support.TestcontainersConfiguration;
import com.studyroom.user.TestUsers;
import com.studyroom.user.TestUsers.TestUser;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * The room browsing API over real HTTP, against PostgreSQL holding the {@link TestRooms} fixture:
 * what each filter, page and sort returns, room details and seats, and who may call them. Requests
 * carry real tokens for committed fixture accounts ({@link TestUsers}).
 *
 * <p>This context has a database of its own, which only the other room tests ({@link RoomQueriesIT}
 * and the {@code Admin*IT} tests) share, and every test starts from the same fixture.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({TestcontainersConfiguration.class, TestUsers.class, TestRooms.class, SqlStatementRecorder.Registration.class})
class RoomBrowsingIT {

    private static final String ROOMS = "/api/v1/rooms";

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

    private final HttpClient http = HttpClient.newHttpClient();

    private Map<String, Long> ids;
    private String student;

    @BeforeEach
    void startFromTheFixture() {
        ids = testRooms.reset();
        student = tokenFor(testUsers.student());
    }

    // ---- Listing and filtering ----

    @Test
    void theListingHasEveryActiveRoomAndNoInactiveOne() throws Exception {
        DocumentContext page = ok(ROOMS);

        assertThat(codes(page)).containsExactlyElementsOf(TestRooms.ACTIVE_BY_CODE);
        assertThat(page.read("$.totalElements", Integer.class)).isEqualTo(7);
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"floor=2", "type=QUIET", "amenity=WHITEBOARD", "amenity=WHITEBOARD&amenity=PROJECTOR",
            "minSeats=15", "floor=2&type=QUIET&amenity=PROJECTOR&minSeats=20", "sort=name&size=50"})
    void theInactiveRoomIsNeverListedEvenWhenItMatches(String query) throws Exception {
        assertThat(codes(ok(ROOMS + "?" + query))).doesNotContain(TestRooms.INACTIVE);
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '|', value = {
            "floor=1|C-101,G-101,Q-101",
            "floor=2|G-201,G-202,Q-201",
            "floor=3|Q-301",
            "type=QUIET|Q-101,Q-201,Q-301",
            "type=GROUP|G-101,G-201,G-202",
            "type=COMPUTER|C-101",
            "amenity=WHITEBOARD|G-101,G-201,Q-201",
            "amenity=PROJECTOR|C-101,G-101,G-202",
            "amenity=DISPLAY_SCREEN|G-101",
            "amenity=MONITOR|C-101",
            "amenity=WHITEBOARD&amenity=PROJECTOR|G-101",
            "minSeats=10|C-101,Q-101,Q-201",
            "minSeats=11|C-101,Q-101",
            "minSeats=1|C-101,G-101,G-201,Q-101,Q-201,Q-301",
            "minSeats=0|C-101,G-101,G-201,G-202,Q-101,Q-201,Q-301",
            "floor=2&type=GROUP&amenity=WHITEBOARD&minSeats=5|G-201",
            "floor=1&amenity=PROJECTOR|C-101,G-101",
            "type=QUIET&minSeats=11|Q-101"})
    void filtersFindExactlyTheMatchingActiveRooms(String query, String expectedCodes) throws Exception {
        DocumentContext page = ok(ROOMS + "?" + query);

        List<String> expected = List.of(expectedCodes.split(","));
        assertThat(codes(page)).containsExactlyElementsOf(expected);
        assertThat(page.read("$.totalElements", Integer.class)).isEqualTo(expected.size());
    }

    @Test
    void minSeatsCountsActiveSeatsOnly() throws Exception {
        // Q-201 has 12 seats, 2 of them retired: 10 count.
        assertThat(codes(ok(ROOMS + "?minSeats=10"))).contains("Q-201");
        assertThat(codes(ok(ROOMS + "?minSeats=11"))).doesNotContain("Q-201");
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"floor=9", "floor=-1", "type=COMPUTER&floor=2", "amenity=DISPLAY_SCREEN&type=QUIET",
            "minSeats=15", "amenity=MONITOR&amenity=WHITEBOARD"})
    void filtersThatMatchNothingGiveAnEmptyPage(String query) throws Exception {
        assertThat(object(ok(ROOMS + "?" + query)))
                .isEqualTo(Map.of("content", List.of(), "page", 0, "size", 10, "totalElements", 0, "totalPages", 0));
    }

    @Test
    void eachListedRoomCarriesItsAmenitiesAndItsActiveSeatCount() throws Exception {
        DocumentContext page = ok(ROOMS);

        assertThat(room(page, "Q-201")).isEqualTo(Map.of(
                "id", ids.get("Q-201").intValue(),
                "code", "Q-201",
                "name", "Quiet Loft",
                "floor", 2,
                "roomType", "QUIET",
                "openingHours", Map.of("opensAt", "09:00:00", "closesAt", "21:00:00"),
                "amenities", List.of("WHITEBOARD"),
                "activeSeats", 10));
        assertThat(room(page, "G-101")).containsEntry("amenities", List.of("WHITEBOARD", "PROJECTOR", "DISPLAY_SCREEN"));
        assertThat(room(page, "Q-101")).containsEntry("amenities", List.of()).containsEntry("activeSeats", 12);
        assertThat(room(page, "G-202")).containsEntry("activeSeats", 0);
        assertThat(room(page, "Q-301")).containsEntry("openingHours", Map.of("opensAt", "07:30:00", "closesAt", "23:00:00"));
    }

    @Test
    void aRoomWithSeveralAmenitiesIsListedAndCountedOnce() throws Exception {
        // G-101 has three amenities: joining room_amenity would list it three times and inflate the totals.
        assertThat(codes(ok(ROOMS + "?size=50"))).containsOnlyOnce("G-101");

        DocumentContext first = ok(ROOMS + "?amenity=WHITEBOARD&size=2");
        assertThat(codes(first)).containsExactly("G-101", "G-201");
        assertThat(first.read("$.totalElements", Integer.class)).isEqualTo(3);
        assertThat(first.read("$.totalPages", Integer.class)).isEqualTo(2);
        assertThat(codes(ok(ROOMS + "?amenity=WHITEBOARD&size=2&page=1"))).containsExactly("Q-201");
    }

    // ---- Pagination ----

    @Test
    void theDefaultIsTheFirstPageOfTen() throws Exception {
        DocumentContext page = ok(ROOMS);

        assertThat(page.read("$.page", Integer.class)).isZero();
        assertThat(page.read("$.size", Integer.class)).isEqualTo(10);
        assertThat(page.read("$.totalPages", Integer.class)).isEqualTo(1);
    }

    @Test
    void pagesSplitTheResultsAndEveryPageCarriesTheTotals() throws Exception {
        assertPage(ok(ROOMS + "?size=3"), List.of("C-101", "G-101", "G-201"), 0, 3, 7, 3);
        assertPage(ok(ROOMS + "?size=3&page=1"), List.of("G-202", "Q-101", "Q-201"), 1, 3, 7, 3);
        assertPage(ok(ROOMS + "?size=3&page=2"), List.of("Q-301"), 2, 3, 7, 3);
        assertPage(ok(ROOMS + "?size=3&page=3"), List.of(), 3, 3, 7, 3);
        assertPage(ok(ROOMS + "?size=3&page=10000"), List.of(), 10000, 3, 7, 3);
    }

    @Test
    void totalsFollowTheFilters() throws Exception {
        assertPage(ok(ROOMS + "?type=GROUP&size=2"), List.of("G-101", "G-201"), 0, 2, 3, 2);
        assertPage(ok(ROOMS + "?type=GROUP&size=2&page=1"), List.of("G-202"), 1, 2, 3, 2);
        assertPage(ok(ROOMS + "?minSeats=1&size=4&page=1"), List.of("Q-201", "Q-301"), 1, 4, 6, 2);
    }

    @Test
    void pagesHoldAtMost50Rooms() throws Exception {
        assertThat(ok(ROOMS + "?size=50").read("$.size", Integer.class)).isEqualTo(50);

        DocumentContext problem = problem(get(ROOMS + "?size=51", student), 400, "VALIDATION_FAILED", ROOMS);
        assertThat(problem.read("$.fieldErrors", List.class))
                .containsExactly(Map.of("field", "size", "message", "must be less than or equal to 50"));
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '|', value = {
            "page=-1|VALIDATION_FAILED", "page=10001|VALIDATION_FAILED", "size=0|VALIDATION_FAILED",
            "minSeats=-1|VALIDATION_FAILED", "sort=price|VALIDATION_FAILED", "sort=name,up|VALIDATION_FAILED",
            "page=abc|INVALID_PARAMETER", "size=abc|INVALID_PARAMETER", "floor=two|INVALID_PARAMETER",
            "type=quiet|INVALID_PARAMETER", "amenity=SAUNA|INVALID_PARAMETER"})
    void invalidParametersAreRejected(String query, String code) throws Exception {
        problem(get(ROOMS + "?" + query, student), 400, code, ROOMS);
    }

    // ---- Sorting ----

    @ParameterizedTest(name = "sort={0}")
    @CsvSource(delimiter = '|', value = {
            "code|C-101,G-101,G-201,G-202,Q-101,Q-201,Q-301",
            "code,asc|C-101,G-101,G-201,G-202,Q-101,Q-201,Q-301",
            "code,desc|Q-301,Q-201,Q-101,G-202,G-201,G-101,C-101",
            "name|Q-101,C-101,G-201,G-101,G-202,Q-201,Q-301",
            "name,desc|Q-301,Q-201,G-202,G-201,G-101,C-101,Q-101",
            "floor|Q-101,G-101,C-101,Q-201,G-201,G-202,Q-301",
            "floor,desc|Q-301,Q-201,G-201,G-202,Q-101,G-101,C-101",
            "type|C-101,G-201,G-101,G-202,Q-201,Q-101,Q-301",
            "type,desc|Q-201,Q-101,Q-301,G-201,G-101,G-202,C-101"})
    void resultsAreSortedByTheChosenFieldWithTiesBrokenById(String sort, String expectedCodes) throws Exception {
        // G-201 and G-101 share a name; G-201 was created first, so its id is lower.
        assertThat(codes(ok(ROOMS + "?sort=" + sort))).containsExactly(expectedCodes.split(","));
    }

    @Test
    void pagingThroughTiesNeverRepeatsOrSkipsARoom() throws Exception {
        // Sorting by floor leaves many ties; the id decides among them, on every page.
        List<String> seen = new ArrayList<>();
        for (int page = 0; page < 4; page++) {
            seen.addAll(codes(ok(ROOMS + "?sort=floor&size=2&page=" + page)));
        }

        assertThat(seen).containsExactly("Q-101", "G-101", "C-101", "Q-201", "G-201", "G-202", "Q-301");
        assertThat(get(ROOMS + "?sort=floor&size=2&page=1", student).body())
                .as("the same request gives the same page").isEqualTo(get(ROOMS + "?sort=floor&size=2&page=1", student).body());
    }

    // ---- Room details ----

    @Test
    void anActiveRoomComesWithItsSeatCounts() throws Exception {
        assertThat(object(ok(ROOMS + "/" + ids.get("Q-201")))).isEqualTo(Map.of(
                "id", ids.get("Q-201").intValue(),
                "code", "Q-201",
                "name", "Quiet Loft",
                "floor", 2,
                "roomType", "QUIET",
                "description", "Quiet desks under the roof.",
                "openingHours", Map.of("opensAt", "09:00:00", "closesAt", "21:00:00"),
                "amenities", List.of("WHITEBOARD"),
                "totalSeats", 12,
                "activeSeats", 10));
    }

    @Test
    void aRoomWithoutDescriptionHasANullOne() throws Exception {
        Map<String, Object> room = object(ok(ROOMS + "/" + ids.get("Q-301")));

        assertThat(room).containsEntry("description", null).containsEntry("totalSeats", 4).containsEntry("activeSeats", 4);
    }

    @Test
    void seatCountsAreReadFromTheDatabaseEveryTime() throws Exception {
        long g202 = ids.get("G-202");
        assertThat(object(ok(ROOMS + "/" + g202))).containsEntry("totalSeats", 3).containsEntry("activeSeats", 0);

        // Bring one retired seat back into service, as an administrator will (Step 10).
        jdbc.update("UPDATE seat SET active = TRUE WHERE room_id = ? AND label = 'A1'", g202);

        assertThat(object(ok(ROOMS + "/" + g202))).containsEntry("totalSeats", 3).containsEntry("activeSeats", 1);
        assertThat(room(ok(ROOMS), "G-202")).containsEntry("activeSeats", 1);
        assertThat(codes(ok(ROOMS + "?minSeats=1"))).contains("G-202");
    }

    @Test
    void anInactiveRoomIsNotFoundExactlyLikeAnUnknownOne() throws Exception {
        long inactive = ids.get(TestRooms.INACTIVE);
        long unknown = inactive + 1000;

        for (long id : List.of(inactive, unknown)) {
            for (String path : List.of(ROOMS + "/" + id, ROOMS + "/" + id + "/seats")) {
                DocumentContext problem = problem(get(path, student), 404, "RESOURCE_NOT_FOUND", path);
                assertThat(problem.read("$.detail", String.class)).isEqualTo("Room " + id + " was not found.");
            }
        }
    }

    // ---- Seats ----

    @Test
    void aRoomsSeatsAreListedInNaturalLabelOrderWithTheirFeatures() throws Exception {
        List<Map<String, Object>> seats = okList(ROOMS + "/" + ids.get("Q-101") + "/seats");

        assertThat(seats).extracting(seat -> seat.get("label"))
                .containsExactly("A1", "A2", "A3", "A4", "A5", "A6", "A7", "A8", "A9", "A10", "A11", "A12");
        for (Map<String, Object> seat : seats) {
            int number = TestRooms.numberOf((String) seat.get("label"));
            assertThat(seat).containsOnlyKeys("id", "label", "hasPowerOutlet", "nearWindow", "active")
                    .containsEntry("hasPowerOutlet", number % 2 == 1)
                    .containsEntry("nearWindow", number <= 2)
                    .containsEntry("active", true);
        }
    }

    @Test
    void retiredSeatsAreLeftOut() throws Exception {
        assertThat(okList(ROOMS + "/" + ids.get("Q-201") + "/seats")).extracting(seat -> seat.get("label"))
                .containsExactly("A1", "A2", "A3", "A4", "A5", "A6", "B1", "B2", "B3", "B4");
    }

    @Test
    void anActiveRoomWithoutActiveSeatsHasAnEmptyList() throws Exception {
        assertThat(okList(ROOMS + "/" + ids.get("G-202") + "/seats")).isEmpty();
    }

    @Test
    void aRoomsSeatsAreItsOwnAndNoOtherRooms() throws Exception {
        List<Long> everyListedSeat = new ArrayList<>();
        for (String code : TestRooms.ACTIVE_BY_CODE) {
            long roomId = ids.get(code);
            List<Long> listed = okList(ROOMS + "/" + roomId + "/seats").stream()
                    .map(seat -> ((Number) seat.get("id")).longValue())
                    .toList();
            List<Long> stored = jdbc.queryForList("SELECT id FROM seat WHERE room_id = ? AND active", Long.class, roomId);
            assertThat(listed).as(code).containsExactlyInAnyOrderElementsOf(stored);
            everyListedSeat.addAll(listed);
        }
        assertThat(everyListedSeat).doesNotHaveDuplicates()
                .hasSize(jdbc.queryForObject("SELECT count(*) FROM seat s JOIN room r ON r.id = s.room_id WHERE s.active AND r.active",
                        Integer.class));
    }

    // ---- Who may browse ----

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {ROOMS, ROOMS + "/{id}", ROOMS + "/{id}/seats"})
    void anonymousRequestsAreTurnedAway(String template) throws Exception {
        String path = template.replace("{id}", String.valueOf(ids.get("Q-101")));

        HttpResponse<String> response = http.send(HttpRequest.newBuilder(uri(path)).GET().build(), HttpResponse.BodyHandlers.ofString());

        problem(response, 401, "AUTHENTICATION_REQUIRED", path);
        assertThat(response.headers().firstValue(HttpHeaders.WWW_AUTHENTICATE)).hasValue("Bearer");
        assertThat(response.body()).doesNotContain("Q-101", "Atrium");
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {ROOMS, ROOMS + "/{id}", ROOMS + "/{id}/seats"})
    void anInvalidTokenIsTurnedAway(String template) throws Exception {
        String path = template.replace("{id}", String.valueOf(ids.get("Q-101")));

        problem(get(path, "not-a-jwt"), 401, "INVALID_ACCESS_TOKEN", path);
    }

    @Test
    void aDisabledAccountsTokenStopsWorkingAtOnce() throws Exception {
        TestUser user = testUsers.student();
        String token = tokenFor(user);
        assertThat(get(ROOMS, token).statusCode()).isEqualTo(200);

        testUsers.disable(user);

        for (String path : List.of(ROOMS, ROOMS + "/" + ids.get("Q-101"), ROOMS + "/" + ids.get("Q-101") + "/seats")) {
            problem(get(path, token), 401, "INVALID_ACCESS_TOKEN", path);
        }
    }

    @Test
    void studentsAndAdministratorsBrowseTheSameActiveRooms() throws Exception {
        String admin = tokenFor(testUsers.admin());
        long q201 = ids.get("Q-201");

        for (String path : List.of(ROOMS + "?size=50", ROOMS + "/" + q201, ROOMS + "/" + q201 + "/seats")) {
            HttpResponse<String> asStudent = get(path, student);
            HttpResponse<String> asAdmin = get(path, admin);
            assertThat(asStudent.statusCode()).as(path).isEqualTo(200);
            assertThat(asAdmin.statusCode()).as(path).isEqualTo(200);
            assertThat(asAdmin.body()).as(path).isEqualTo(asStudent.body());
        }
        // Not even an administrator gets an inactive room here; managing rooms comes with the admin API.
        String inactive = ROOMS + "/" + ids.get(TestRooms.INACTIVE);
        problem(get(inactive, admin), 404, "RESOURCE_NOT_FOUND", inactive);
    }

    // ---- Helpers ----

    private String tokenFor(TestUser user) {
        return tokens.issue(user.id(), user.role()).value();
    }

    private HttpResponse<String> get(String path, String token) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(uri(path))
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                .GET()
                .build();
        return http.send(request, HttpResponse.BodyHandlers.ofString());
    }

    /** GETs the path as the student, expecting 200 and JSON. */
    private DocumentContext ok(String path) throws Exception {
        HttpResponse<String> response = get(path, student);
        assertThat(response.statusCode()).as("%s: %s", path, response.body()).isEqualTo(200);
        assertThat(response.headers().firstValue(HttpHeaders.CONTENT_TYPE)).hasValueSatisfying(type ->
                assertThat(MediaType.parseMediaType(type).isCompatibleWith(MediaType.APPLICATION_JSON)).isTrue());
        return JsonPath.parse(response.body());
    }

    private List<Map<String, Object>> okList(String path) throws Exception {
        return ok(path).read("$");
    }

    /** The whole JSON document as an object. */
    private static Map<String, Object> object(DocumentContext json) {
        return json.read("$");
    }
    private URI uri(String path) {
        return URI.create("http://localhost:" + port + path);
    }

    private static List<String> codes(DocumentContext page) {
        return page.read("$.content[*].code");
    }

    /** The listed room with this code. */
    private static Map<String, Object> room(DocumentContext page, String code) {
        List<Map<String, Object>> matches = page.read("$.content[?(@.code == '" + code + "')]");
        assertThat(matches).as(code).hasSize(1);
        return matches.getFirst();
    }

    private static void assertPage(DocumentContext page, List<String> codes, int number, int size, int totalElements,
            int totalPages) {
        assertThat(codes(page)).containsExactlyElementsOf(codes);
        assertThat(page.read("$.page", Integer.class)).isEqualTo(number);
        assertThat(page.read("$.size", Integer.class)).isEqualTo(size);
        assertThat(page.read("$.totalElements", Integer.class)).isEqualTo(totalElements);
        assertThat(page.read("$.totalPages", Integer.class)).isEqualTo(totalPages);
    }

    private static DocumentContext problem(HttpResponse<String> response, int status, String code, String instance) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
        assertThat(response.headers().firstValue(HttpHeaders.CONTENT_TYPE)).hasValueSatisfying(type ->
                assertThat(MediaType.parseMediaType(type).equalsTypeAndSubtype(MediaType.APPLICATION_PROBLEM_JSON)).isTrue());
        DocumentContext json = JsonPath.parse(response.body());
        assertThat(json.read("$.status", Integer.class)).isEqualTo(status);
        assertThat(json.read("$.code", String.class)).isEqualTo(code);
        assertThat(json.read("$.instance", String.class)).isEqualTo(instance);
        return json;
    }

}


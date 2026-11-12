package com.studyroom.room;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.studyroom.security.TokenService;
import com.studyroom.support.ApiClient;
import com.studyroom.support.ApiClient.Reply;
import com.studyroom.support.SqlStatementRecorder;
import com.studyroom.support.TestcontainersConfiguration;
import com.studyroom.user.Role;
import com.studyroom.user.TestUsers;
import com.studyroom.user.TestUsers.TestUser;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.AuthenticationCredentialsNotFoundException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;

/**
 * Who may manage rooms, over real HTTP with real tokens for committed accounts: administrators only,
 * decided by the account as the database holds it at the time of each request. Anonymous callers
 * get 401, students 403, and neither changes anything. A disabled administrator is turned away at
 * once, and so is a demoted one, with the token they already hold. The service enforces the same
 * rule on its own ({@code @PreAuthorize}).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({TestcontainersConfiguration.class, TestUsers.class, TestRooms.class, SqlStatementRecorder.Registration.class})
class AdminAccessIT {

    /** A digest of every room, seat and amenity row, to show that a rejected request changed nothing. */
    private static final String ROOM_DATA_FINGERPRINT = """
            SELECT md5(string_agg(t, '|' ORDER BY t)) FROM (
              SELECT 'r' || r::text AS t FROM room r
              UNION ALL SELECT 's' || s::text FROM seat s
              UNION ALL SELECT 'a' || a::text FROM room_amenity a) rows""";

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
    private RoomAdministrationService service;

    private ApiClient api;
    private Map<String, Long> ids;

    @BeforeEach
    void startFromTheFixture() {
        api = new ApiClient(port);
        ids = testRooms.reset();
    }

    @AfterEach
    void clearSecurityContext() {
        SecurityContextHolder.clearContext();
    }

    // ---- Roles ----

    @Test
    void anonymousRequestsAreAskedToAuthenticateAndChangeNothing() {
        String before = fingerprint();

        for (Call call : everyEndpoint()) {
            Reply reply = api.send(call.method(), call.path(), null, call.body());
            reply.problem(401, "AUTHENTICATION_REQUIRED");
            assertThat(reply.headers().firstValue("WWW-Authenticate")).as(reply.request()).hasValue("Bearer");
        }

        assertThat(fingerprint()).isEqualTo(before);
    }

    @Test
    void studentsAreDeniedEveryEndpointAndChangeNothing() {
        String student = ApiClient.tokenFor(tokens, testUsers.student());
        String before = fingerprint();

        for (Call call : everyEndpoint()) {
            api.send(call.method(), call.path(), student, call.body()).problem(403, "ACCESS_DENIED");
        }

        assertThat(fingerprint()).isEqualTo(before);
        assertThat(api.get("/api/v1/rooms", student).expect(200).read("$.totalElements", Integer.class))
                .as("students keep browsing as before").isEqualTo(7);
    }

    @Test
    void administratorsCanUseEveryEndpoint() {
        String admin = ApiClient.tokenFor(tokens, testUsers.admin());

        for (Call call : everyEndpoint()) {
            int status = api.send(call.method(), call.path(), admin, call.body()).status();
            assertThat(status).as("%s %s", call.method(), call.path()).isIn(200, 201);
        }
    }

    // ---- The account as the database holds it ----

    @Test
    void aDisabledAdministratorIsTurnedAwayAtOnce() {
        TestUser account = testUsers.admin();
        String token = ApiClient.tokenFor(tokens, account);
        api.get("/api/v1/admin/rooms", token).expect(200);
        String before = fingerprint();

        testUsers.disable(account);

        api.patch(roomPath("Q-201"), token, Map.of("name", "Too Late", "version", 0)).problem(401, "INVALID_ACCESS_TOKEN");
        api.get("/api/v1/admin/rooms", token).problem(401, "INVALID_ACCESS_TOKEN");
        assertThat(fingerprint()).isEqualTo(before);
    }

    @Test
    void aDemotedAdministratorLosesAccessWithTheTokenTheyAlreadyHold() {
        TestUser account = testUsers.admin();
        String token = ApiClient.tokenFor(tokens, account);
        api.patch(roomPath("Q-201"), token, Map.of("name", "Before Demotion", "version", 0)).expect(200);

        testUsers.changeRole(account, Role.STUDENT);

        api.patch(roomPath("Q-201"), token, Map.of("name", "After Demotion", "version", 1)).problem(403, "ACCESS_DENIED");
        api.get("/api/v1/admin/rooms", token).problem(403, "ACCESS_DENIED");
        assertThat(jdbc.queryForMap("SELECT name, version FROM room WHERE id = ?", ids.get("Q-201")))
                .isEqualTo(Map.of("name", "Before Demotion", "version", 1L));
        api.get("/api/v1/rooms", token).expect(200);

        testUsers.changeRole(account, Role.ADMIN);

        api.patch(roomPath("Q-201"), token, Map.of("name", "Promoted Again", "version", 1)).expect(200);
    }

    // ---- Method security ----

    @Test
    void theServiceItselfServesAdministratorsOnly() {
        long id = ids.get("Q-201");

        assertThatThrownBy(() -> service.getRoom(id)).isInstanceOf(AuthenticationCredentialsNotFoundException.class);

        authenticate("ROLE_STUDENT");
        assertThatThrownBy(() -> service.getRoom(id)).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(() -> service.changeRoomStatus(id, new UpdateRoomStatusRequest(false, 0L), null))
                .isInstanceOf(AccessDeniedException.class);
        assertThat(jdbc.queryForObject("SELECT active FROM room WHERE id = ?", Boolean.class, id)).isTrue();

        authenticate("ROLE_ADMIN");
        assertThat(service.getRoom(id).code()).isEqualTo("Q-201");
    }

    // ---- Helpers ----

    /** One request to each administrative endpoint, valid for an administrator on the fixture. */
    private List<Call> everyEndpoint() {
        long seatId = jdbc.queryForObject("SELECT id FROM seat WHERE room_id = ? AND label = 'A1'", Long.class, ids.get("Q-201"));
        return List.of(
                new Call("GET", "/api/v1/admin/rooms", null),
                new Call("GET", roomPath("Q-201"), null),
                new Call("POST", "/api/v1/admin/rooms", Map.of("code", "N-001", "name", "New Room", "floor", 1,
                        "roomType", "GROUP", "openingHours", Map.of("opensAt", "08:00", "closesAt", "20:00"))),
                new Call("PATCH", roomPath("Q-201"), Map.of("name", "Renamed", "version", 0)),
                new Call("PATCH", roomPath("Q-301") + "/status", Map.of("active", false, "version", 0)),
                new Call("POST", roomPath("G-202") + "/seats", Map.of("seats", List.of(Map.of("label", "N1")))),
                new Call("PATCH", "/api/v1/admin/seats/" + seatId, Map.of("active", false, "version", 0)));
    }

    private String roomPath(String code) {
        return "/api/v1/admin/rooms/" + ids.get(code);
    }

    private String fingerprint() {
        return jdbc.queryForObject(ROOM_DATA_FINGERPRINT, String.class);
    }

    private static void authenticate(String authority) {
        SecurityContextHolder.getContext().setAuthentication(UsernamePasswordAuthenticationToken.authenticated(
                "fixture", null, List.of(new SimpleGrantedAuthority(authority))));
    }

    private record Call(String method, String path, Object body) {
    }
}

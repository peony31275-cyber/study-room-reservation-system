package com.studyroom.security;

import static com.studyroom.security.SecurityProbes.ADMIN_PROBE;
import static com.studyroom.security.SecurityProbes.ADMIN_SERVICE;
import static com.studyroom.security.SecurityProbes.WHOAMI;
import static org.assertj.core.api.Assertions.assertThat;

import com.jayway.jsonpath.DocumentContext;
import com.jayway.jsonpath.JsonPath;
import com.studyroom.support.TestJwts;
import com.studyroom.support.TestcontainersConfiguration;
import com.studyroom.user.Role;
import com.studyroom.user.TestUsers;
import com.studyroom.user.TestUsers.TestUser;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import tools.jackson.databind.json.JsonMapper;

/**
 * Authorization follows the account as PostgreSQL stores it, over real HTTP, for tokens issued
 * before the account changed: disabled, re-enabled, deleted, demoted or promoted.
 *
 * <p>Tokens come from real logins. The changes are plain SQL on the committed rows
 * ({@link TestUsers}), so only the database knows about them; the tokens still carry the claims they
 * were issued with. The probes ({@link SecurityProbes}) stand in for student and admin endpoints,
 * and for a {@code @PreAuthorize} service.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({TestcontainersConfiguration.class, TestUsers.class, SecurityProbes.class})
@ExtendWith(OutputCaptureExtension.class)
class DatabaseBackedAuthorizationIT {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String USERS_ME = "/api/v1/users/me";

    @LocalServerPort
    private int port;

    @Autowired
    private TestUsers testUsers;

    @Autowired
    private TokenService tokens;

    private final HttpClient http = HttpClient.newHttpClient();

    // ---- Disabled and deleted accounts ----

    @Test
    void disablingAnAccountStopsItsExistingTokenAtOnce(CapturedOutput output) throws Exception {
        TestUser student = testUsers.student();
        String token = login(student);
        assertThat(get(USERS_ME, token).statusCode()).isEqualTo(200);

        testUsers.disable(student);

        assertInvalidToken(get(USERS_ME, token), USERS_ME);
        assertThat(output.getAll())
                .contains("Access token rejected: account " + student.id() + " is disabled")
                .doesNotContain(token);
    }

    @Test
    void reEnablingTheAccountRestoresAccessForTheSameToken() throws Exception {
        TestUser student = testUsers.student();
        String token = login(student);
        testUsers.disable(student);
        assertInvalidToken(get(WHOAMI, token), WHOAMI);

        testUsers.enable(student);

        assertThat(get(WHOAMI, token).statusCode()).isEqualTo(200);
    }

    @Test
    void deletingAnAccountStopsItsExistingToken(CapturedOutput output) throws Exception {
        TestUser student = testUsers.student();
        String token = login(student);
        assertThat(get(WHOAMI, token).statusCode()).isEqualTo(200);

        testUsers.delete(student);

        assertInvalidToken(get(WHOAMI, token), WHOAMI);
        assertThat(output.getAll()).contains("Access token rejected: account " + student.id() + " no longer exists");
    }

    @Test
    void aDisabledAccountAndADeletedOneGetTheSameAnswer() throws Exception {
        TestUser disabled = testUsers.student();
        TestUser deleted = testUsers.student();
        String disabledToken = login(disabled);
        String deletedToken = login(deleted);
        testUsers.disable(disabled);
        testUsers.delete(deleted);

        HttpResponse<String> disabledResponse = get(WHOAMI, disabledToken);
        HttpResponse<String> deletedResponse = get(WHOAMI, deletedToken);

        assertThat(disabledResponse.statusCode()).isEqualTo(401).isEqualTo(deletedResponse.statusCode());
        assertThat(disabledResponse.headers().firstValue(HttpHeaders.WWW_AUTHENTICATE))
                .isEqualTo(deletedResponse.headers().firstValue(HttpHeaders.WWW_AUTHENTICATE));
        assertThat(withoutTimestamp(disabledResponse)).isEqualTo(withoutTimestamp(deletedResponse));
    }

    @Test
    void aDisabledAdminIsTurnedAwayBeforeAnyRoleCheck() throws Exception {
        TestUser admin = testUsers.admin();
        String token = login(admin);
        testUsers.disable(admin);

        // 401, not 403: the token no longer authenticates anyone, so no role is considered.
        assertInvalidToken(get(ADMIN_PROBE, token), ADMIN_PROBE);
        assertInvalidToken(get(ADMIN_SERVICE, token), ADMIN_SERVICE);
    }

    // ---- Role changes ----

    @Test
    void aDemotedAdminLosesAdminAccessWithTheTokenTheyAlreadyHold() throws Exception {
        TestUser admin = testUsers.admin();
        String token = login(admin);
        assertThat(get(ADMIN_PROBE, token).statusCode()).isEqualTo(200);
        assertThat(get(ADMIN_SERVICE, token).statusCode()).isEqualTo(200);

        testUsers.changeRole(admin, Role.STUDENT);

        assertAccessDenied(get(ADMIN_PROBE, token), ADMIN_PROBE);
        assertAccessDenied(get(ADMIN_SERVICE, token), ADMIN_SERVICE);
        assertThat(get("/actuator/env", token).statusCode()).as("an admin would get 404").isEqualTo(403);
        assertThat(json(get(WHOAMI, token))).isEqualTo(Map.of("id", (int) admin.id(), "role", "STUDENT"));
        assertThat(JsonPath.parse(get(USERS_ME, token).body()).read("$.role", String.class)).isEqualTo("STUDENT");
        // The token itself still says ADMIN: only the database changed.
        assertThat(TestJwts.payload(token)).containsEntry("role", "ADMIN");
    }

    @Test
    void aPromotedStudentGetsAdminAccessWithTheTokenTheyAlreadyHold() throws Exception {
        TestUser student = testUsers.student();
        String token = login(student);
        assertAccessDenied(get(ADMIN_PROBE, token), ADMIN_PROBE);

        testUsers.changeRole(student, Role.ADMIN);

        assertThat(json(get(ADMIN_PROBE, token))).isEqualTo(Map.of("id", (int) student.id(), "role", "ADMIN"));
        assertThat(JsonPath.parse(get(ADMIN_SERVICE, token).body()).read("$.result", String.class))
                .isEqualTo("admin work done");
        assertThat(TestJwts.payload(token)).containsEntry("role", "STUDENT");
    }

    @Test
    void anOutdatedAdminClaimNeverOverridesTheDatabaseRole() throws Exception {
        // A genuine token, signed with the real key, whose role claim says ADMIN for an account the
        // database holds as a student: what an administrator's token looks like after a demotion.
        TestUser student = testUsers.student();
        String outdatedAdminToken = tokens.issue(student.id(), Role.ADMIN).value();
        assertThat(TestJwts.payload(outdatedAdminToken)).containsEntry("role", "ADMIN");

        assertAccessDenied(get(ADMIN_PROBE, outdatedAdminToken), ADMIN_PROBE);
        assertAccessDenied(get(ADMIN_SERVICE, outdatedAdminToken), ADMIN_SERVICE);
        assertThat(get("/actuator/env", outdatedAdminToken).statusCode()).isEqualTo(403);
        assertThat(json(get(WHOAMI, outdatedAdminToken))).isEqualTo(Map.of("id", (int) student.id(), "role", "STUDENT"));
    }

    @Test
    void aGenuineTokenForAnAccountThatDoesNotExistIsRejected() throws Exception {
        // Correctly signed, so only the database can tell that no such account exists.
        String token = tokens.issue(Long.MAX_VALUE, Role.ADMIN).value();

        assertInvalidToken(get(ADMIN_PROBE, token), ADMIN_PROBE);
    }

    // ---- Helpers ----

    /** Logs in over HTTP, as a client would, and returns the access token. */
    private String login(TestUser user) throws Exception {
        String body = JSON.writeValueAsString(Map.of("email", user.email(), "password", user.password()));
        HttpRequest request = HttpRequest.newBuilder(uri("/api/v1/auth/login"))
                .header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
        HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        return JsonPath.parse(response.body()).read("$.accessToken", String.class);
    }

    private HttpResponse<String> get(String path, String accessToken) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(uri(path))
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + accessToken)
                .GET()
                .build();
        return http.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private URI uri(String path) {
        return URI.create("http://localhost:" + port + path);
    }

    private static void assertInvalidToken(HttpResponse<String> response, String path) {
        DocumentContext json = assertProblem(response, 401, "INVALID_ACCESS_TOKEN", path);
        assertThat(json.read("$.detail", String.class)).isEqualTo(ProblemAuthenticationEntryPoint.INVALID_TOKEN_DETAIL);
        assertThat(response.headers().firstValue(HttpHeaders.WWW_AUTHENTICATE)).hasValue("Bearer error=\"invalid_token\"");
    }

    private static void assertAccessDenied(HttpResponse<String> response, String path) {
        assertProblem(response, 403, "ACCESS_DENIED", path);
        assertThat(response.headers().firstValue(HttpHeaders.WWW_AUTHENTICATE))
                .hasValue("Bearer error=\"insufficient_scope\"");
    }

    private static DocumentContext assertProblem(HttpResponse<String> response, int status, String code, String instance) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
        assertThat(response.headers().firstValue(HttpHeaders.CONTENT_TYPE)).hasValueSatisfying(type ->
                assertThat(MediaType.parseMediaType(type).equalsTypeAndSubtype(MediaType.APPLICATION_PROBLEM_JSON)).isTrue());
        DocumentContext json = JsonPath.parse(response.body());
        assertThat(json.read("$.status", Integer.class)).isEqualTo(status);
        assertThat(json.read("$.code", String.class)).isEqualTo(code);
        assertThat(json.read("$.instance", String.class)).isEqualTo(instance);
        return json;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> json(HttpResponse<String> response) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        return JSON.readValue(response.body(), Map.class);
    }

    /** The problem document without its timestamp, the one member that differs between requests. */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> withoutTimestamp(HttpResponse<String> response) {
        Map<String, Object> problem = new LinkedHashMap<>(JSON.readValue(response.body(), Map.class));
        problem.remove("timestamp");
        return problem;
    }
}

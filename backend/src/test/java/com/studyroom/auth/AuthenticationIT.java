package com.studyroom.auth;

import static org.assertj.core.api.Assertions.assertThat;

import com.jayway.jsonpath.DocumentContext;
import com.jayway.jsonpath.JsonPath;
import com.studyroom.support.TestcontainersConfiguration;
import com.studyroom.user.TestUsers;
import com.studyroom.user.TestUsers.TestUser;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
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
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import tools.jackson.databind.json.JsonMapper;

/**
 * Login and the token it issues, over real HTTP against the complete application and a real
 * PostgreSQL container. The accounts are controlled fixtures ({@link TestUsers}), created per test.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({TestcontainersConfiguration.class, TestUsers.class})
@ExtendWith(OutputCaptureExtension.class)
class AuthenticationIT {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    @LocalServerPort
    private int port;

    @Autowired
    private TestUsers testUsers;

    @Autowired
    private JwtDecoder jwtDecoder;

    private final HttpClient http = HttpClient.newHttpClient();

    // ---- Successful logins ----

    @Test
    void aStudentLogsInAndGetsABearerTokenThatMayNotBeCached() throws Exception {
        TestUser student = testUsers.student();

        HttpResponse<String> response = login(Map.of("email", student.email(), "password", student.password()));

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(MediaType.parseMediaType(contentType(response)).isCompatibleWith(MediaType.APPLICATION_JSON)).isTrue();
        DocumentContext json = JsonPath.parse(response.body());
        assertThat(json.read("$", Map.class)).containsOnlyKeys("accessToken", "tokenType", "expiresIn");
        assertThat(json.read("$.tokenType", String.class)).isEqualTo("Bearer");
        assertThat(json.read("$.expiresIn", Integer.class)).isEqualTo(3600);
        assertThat(response.headers().firstValue(HttpHeaders.CACHE_CONTROL)).hasValue("no-store");
        assertThat(response.headers().firstValue(HttpHeaders.PRAGMA)).hasValue("no-cache");
        assertThat(response.headers().firstValue(HttpHeaders.SET_COOKIE)).as("no session is created").isEmpty();
    }

    @Test
    void theTokenCarriesTheAccountsIdAndRoleFromTheDatabase() throws Exception {
        TestUser student = testUsers.student();

        Jwt token = jwtDecoder.decode(accessToken(student));

        assertThat(token.getSubject()).isEqualTo(Long.toString(student.id()));
        assertThat(token.getClaimAsString("role")).isEqualTo("STUDENT");
        assertThat(token.getClaimAsString("iss")).isEqualTo("study-room-reservation");
        assertThat(Duration.between(token.getIssuedAt(), token.getExpiresAt())).isEqualTo(Duration.ofMinutes(60));
        assertThat(token.getId()).isNotBlank();
    }

    @Test
    void anAdminTokenCarriesTheAdminRole() throws Exception {
        TestUser admin = testUsers.admin();

        assertThat(jwtDecoder.decode(accessToken(admin)).getClaimAsString("role")).isEqualTo("ADMIN");
    }

    @Test
    void theTokenAuthenticatesUsersMe() throws Exception {
        TestUser student = testUsers.student();

        HttpResponse<String> response = get("/api/v1/users/me", accessToken(student));

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(JsonPath.parse(response.body()).read("$", Map.class)).isEqualTo(Map.of(
                "id", (int) student.id(),
                "email", student.email(),
                "fullName", "Fixture STUDENT",
                "role", "STUDENT"));
        assertThat(response.body()).doesNotContainIgnoringCase("password").doesNotContain("$2a$");
    }

    @Test
    void emailsAreNormalizedAtLogin() throws Exception {
        TestUser student = testUsers.student();
        String typed = "  " + student.email().toUpperCase(Locale.ROOT) + " ";

        assertThat(login(Map.of("email", typed, "password", student.password())).statusCode()).isEqualTo(200);
    }

    @Test
    void aRoleSentWithTheLoginIsRefusedOutright() throws Exception {
        TestUser student = testUsers.student();

        HttpResponse<String> response = login(Map.of(
                "email", student.email(), "password", student.password(), "role", "ADMIN"));

        // Request bodies are read strictly: a member the login doesn't have is neither used nor
        // silently dropped, and no token is issued, whatever role it asks for.
        assertThat(response.statusCode()).isEqualTo(400);
        DocumentContext json = JsonPath.parse(response.body());
        assertThat(json.read("$.code", String.class)).isEqualTo("MALFORMED_REQUEST");
        assertThat(json.read("$.detail", String.class)).isEqualTo("Field 'role' isn't recognized.");
        assertThat(response.body()).doesNotContain("accessToken", student.password(), "ADMIN");
    }

    @Test
    void aStaleTokenSentWithTheLoginDoesNotBlockIt() throws Exception {
        TestUser student = testUsers.student();
        HttpRequest request = loginRequest(Map.of("email", student.email(), "password", student.password()))
                .header(HttpHeaders.AUTHORIZATION, "Bearer expired.or.garbage")
                .build();

        assertThat(http.send(request, HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(200);
    }

    // ---- Rejected logins: one answer for every reason ----

    @Test
    void aWrongPasswordIsRejected() throws Exception {
        TestUser student = testUsers.student();

        HttpResponse<String> response = login(Map.of("email", student.email(), "password", "Wrong-Passw0rd!"));

        assertThat(response.statusCode()).isEqualTo(401);
        assertThat(MediaType.parseMediaType(contentType(response)).equalsTypeAndSubtype(MediaType.APPLICATION_PROBLEM_JSON)).isTrue();
        DocumentContext json = JsonPath.parse(response.body());
        assertThat(json.read("$.code", String.class)).isEqualTo("INVALID_CREDENTIALS");
        assertThat(json.read("$.detail", String.class)).isEqualTo(InvalidCredentialsException.DETAIL);
        assertThat(response.body()).doesNotContain("accessToken");
    }

    @Test
    void anUnknownEmailAWrongPasswordAndADisabledAccountGetTheSameAnswer() throws Exception {
        TestUser student = testUsers.student();
        TestUser disabled = testUsers.disabledStudent();

        List<HttpResponse<String>> responses = List.of(
                login(Map.of("email", "nobody-" + student.email(), "password", student.password())),
                login(Map.of("email", student.email(), "password", "Wrong-Passw0rd!")),
                login(Map.of("email", disabled.email(), "password", disabled.password())));

        assertThat(responses).extracting(HttpResponse::statusCode).containsOnly(401);
        assertThat(responses).extracting(response -> response.headers().firstValue(HttpHeaders.WWW_AUTHENTICATE))
                .allSatisfy(challenge -> assertThat(challenge).isEmpty());
        assertThat(responses).extracting(AuthenticationIT::withoutTimestamp)
                .containsOnly(withoutTimestamp(responses.getFirst()));
    }

    @Test
    void aPasswordLongerThanBcryptAcceptsIsRejectedLikeAWrongOne() throws Exception {
        TestUser student = testUsers.student();

        // The fixture password followed by more than 72 bytes: BCrypt would read only the start.
        HttpResponse<String> response = login(Map.of("email", student.email(),
                "password", student.password() + "x".repeat(72)));

        assertThat(response.statusCode()).isEqualTo(401);
        assertThat(JsonPath.parse(response.body()).read("$.code", String.class)).isEqualTo("INVALID_CREDENTIALS");
    }

    @Test
    void anInvalidLoginRequestIsRejectedWithoutEchoingThePassword() throws Exception {
        HttpResponse<String> response = login(Map.of("email", "", "password", "Secret-Passw0rd!"));

        assertThat(response.statusCode()).isEqualTo(400);
        assertThat(JsonPath.parse(response.body()).read("$.code", String.class)).isEqualTo("VALIDATION_FAILED");
        assertThat(response.body()).doesNotContain("Secret-Passw0rd!");
    }

    // ---- Logs ----

    @Test
    void neitherPasswordsNorTokensAreLogged(CapturedOutput output) throws Exception {
        TestUser student = testUsers.student();
        String token = accessToken(student);
        login(Map.of("email", student.email(), "password", "Wrong-Passw0rd!"));

        assertThat(output.getAll())
                .as("the login was logged, so the capture works")
                .contains("Login succeeded for user " + student.id())
                .doesNotContain(student.password(), "Wrong-Passw0rd!", token);
    }

    // ---- Helpers ----

    private String accessToken(TestUser user) throws Exception {
        HttpResponse<String> response = login(Map.of("email", user.email(), "password", user.password()));
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        return JsonPath.parse(response.body()).read("$.accessToken", String.class);
    }

    private HttpResponse<String> login(Map<String, String> body) throws Exception {
        return http.send(loginRequest(body).build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpRequest.Builder loginRequest(Map<String, String> body) {
        return HttpRequest.newBuilder(uri("/api/v1/auth/login"))
                .header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)));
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

    private static String contentType(HttpResponse<String> response) {
        return response.headers().firstValue(HttpHeaders.CONTENT_TYPE).orElseThrow();
    }

    /** The problem document without its timestamp, the one member that differs between requests. */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> withoutTimestamp(HttpResponse<String> response) {
        Map<String, Object> problem = new LinkedHashMap<>(JSON.readValue(response.body(), Map.class));
        problem.remove("timestamp");
        return problem;
    }
}

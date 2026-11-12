package com.studyroom.auth;

import static com.studyroom.security.SecurityProbes.ADMIN_PROBE;
import static com.studyroom.security.SecurityProbes.ADMIN_SERVICE;
import static com.studyroom.security.SecurityProbes.WHOAMI;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.params.provider.Arguments.arguments;

import com.jayway.jsonpath.DocumentContext;
import com.jayway.jsonpath.JsonPath;
import com.studyroom.security.SecurityProbes;
import com.studyroom.support.TestcontainersConfiguration;
import com.studyroom.user.TestUsers;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import tools.jackson.databind.json.JsonMapper;

/**
 * Student registration over real HTTP, against the complete application and a real PostgreSQL
 * container: what's stored, the way to an authorized request, duplicates (one email, many competing
 * requests included), rejected input, and that registering opens nothing else.
 *
 * <p>Each test registers its own accounts, with unique emails, in the throwaway database. The
 * imports match {@code SecurityRulesIT}'s, so both share one application context and container;
 * the probes ({@link SecurityProbes}) stand in for administrative endpoints.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({TestcontainersConfiguration.class, TestUsers.class, SecurityProbes.class})
@ExtendWith(OutputCaptureExtension.class)
class RegistrationIT {

    private static final String REGISTER = "/api/v1/auth/register";
    private static final String LOGIN = "/api/v1/auth/login";
    private static final String USERS_ME = "/api/v1/users/me";
    private static final String PASSWORD = "Registration-Passw0rd";
    private static final String DUPLICATE_DETAIL = "An account with this email address already exists.";

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final AtomicInteger SEQUENCE = new AtomicInteger();

    @LocalServerPort
    private int port;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private PasswordEncoder passwordEncoder;

    @Autowired
    private JwtDecoder jwtDecoder;

    @Autowired
    private TestUsers testUsers;

    private final HttpClient http = HttpClient.newHttpClient();

    // ---- A new account ----

    @Test
    void aNewStudentIsRegisteredWith201AndASafeResponse() throws Exception {
        String email = uniqueEmail();

        HttpResponse<String> response = register(email, PASSWORD, "Test Student");

        assertThat(response.statusCode()).isEqualTo(201);
        assertThat(MediaType.parseMediaType(contentType(response)).isCompatibleWith(MediaType.APPLICATION_JSON)).isTrue();
        Map<String, Object> body = json(response);
        assertThat(body).containsOnlyKeys("id", "email", "fullName", "role")
                .containsEntry("email", email)
                .containsEntry("fullName", "Test Student")
                .containsEntry("role", "STUDENT");
        assertThat(((Number) body.get("id")).longValue()).isPositive();
        // No credential, and no automatic login: no token, no session cookie.
        assertThat(response.body()).doesNotContainIgnoringCase("password").doesNotContain("$2a$", "accessToken");
        assertThat(response.headers().firstValue(HttpHeaders.SET_COOKIE)).isEmpty();
    }

    @Test
    void theAccountIsStoredNormalizedEnabledAndAsAStudent() throws Exception {
        String email = uniqueEmail();

        long id = idOf(register("  " + email.toUpperCase(Locale.ROOT) + " \t", PASSWORD, "  Test   Student  "));

        assertThat(jdbc.queryForMap("SELECT email, full_name, role, enabled FROM app_user WHERE id = ?", id))
                .containsEntry("email", email)
                .containsEntry("full_name", "Test   Student")
                .containsEntry("role", "STUDENT")
                .containsEntry("enabled", true);
    }

    @Test
    void thePasswordIsStoredOnlyAsABcryptHash() throws Exception {
        long id = idOf(register(uniqueEmail(), PASSWORD, "Test Student"));

        String hash = storedHash(id);

        assertThat(hash).startsWith("$2a$10$").hasSize(60).doesNotContain(PASSWORD);
        assertThat(passwordEncoder.matches(PASSWORD, hash)).isTrue();
    }

    // ---- From registration to an authorized request ----

    @Test
    void aRegisteredStudentLogsInAndReadsTheirOwnAccount() throws Exception {
        String email = uniqueEmail();
        long id = idOf(register(email, PASSWORD, "Test Student"));

        String token = login(email, PASSWORD);

        Jwt jwt = jwtDecoder.decode(token);
        assertThat(jwt.getSubject()).isEqualTo(Long.toString(id));
        assertThat(jwt.getClaimAsString("role")).isEqualTo("STUDENT");
        HttpResponse<String> me = get(USERS_ME, token);
        assertThat(me.statusCode()).isEqualTo(200);
        assertThat(json(me)).isEqualTo(Map.of("id", (int) id, "email", email, "fullName", "Test Student", "role", "STUDENT"));
    }

    @Test
    void theLoginNeedsThePasswordExactlyAsRegistered() throws Exception {
        String email = uniqueEmail();
        String spaced = "  spaced Passw0rd  ";
        idOf(register(email, spaced, "Test Student"));

        assertThat(loginResponse(email, spaced).statusCode()).isEqualTo(200);
        assertThat(loginResponse(email, spaced.strip()).statusCode()).as("not trimmed").isEqualTo(401);
        assertThat(loginResponse(email, "  SPACED Passw0rd  ").statusCode()).as("case-sensitive").isEqualTo(401);
    }

    @Test
    void aMultibytePasswordWorksEndToEnd() throws Exception {
        String email = uniqueEmail();
        String password = "密码密码";   // 4 characters, 12 bytes in UTF-8

        idOf(register(email, password, "Test Student"));

        assertThat(loginResponse(email, password).statusCode()).isEqualTo(200);
        assertThat(loginResponse(email, "密码密").statusCode()).isEqualTo(401);
    }

    // ---- Duplicates ----

    @Test
    void aDuplicateEmailIs409AndLeavesTheExistingAccountAlone() throws Exception {
        String email = uniqueEmail();
        long id = idOf(register(email, PASSWORD, "First Owner"));
        String hash = storedHash(id);

        assertDuplicate(register(email, "Another-Passw0rd", "Second Try"));

        assertThat(accountsWithEmail(email)).isEqualTo(1);
        assertThat(jdbc.queryForMap("SELECT full_name, password_hash FROM app_user WHERE id = ?", id))
                .containsEntry("full_name", "First Owner")
                .containsEntry("password_hash", hash);
        assertThat(loginResponse(email, PASSWORD).statusCode()).isEqualTo(200);
        assertThat(loginResponse(email, "Another-Passw0rd").statusCode()).isEqualTo(401);
    }

    @Test
    void aDifferentlyCapitalizedOrPaddedEmailIsADuplicate() throws Exception {
        String email = uniqueEmail();
        idOf(register(email, PASSWORD, "First Owner"));

        for (String variant : List.of(email.toUpperCase(Locale.ROOT), capitalized(email), "  " + email + "\t")) {
            assertDuplicate(register(variant, PASSWORD, "Variant"));
        }
        assertThat(accountsWithEmail(email)).isEqualTo(1);
    }

    @Test
    void anAccountCreatedAnyOtherWayBlocksRegistrationToo() throws Exception {
        String existing = testUsers.student().email();

        assertDuplicate(register(existing.toUpperCase(Locale.ROOT), PASSWORD, "Copycat"));

        assertThat(accountsWithEmail(existing)).isEqualTo(1);
    }

    @Test
    void concurrentRegistrationsOfOneEmailCreateExactlyOneAccount() throws Exception {
        String email = uniqueEmail();
        int attempts = 12;
        long idBefore = idOf(register(uniqueEmail(), PASSWORD, "Before the race"));
        CountDownLatch ready = new CountDownLatch(attempts);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<HttpResponse<String>>> futures = new ArrayList<>();

        try (ExecutorService pool = Executors.newFixedThreadPool(attempts)) {
            for (int i = 0; i < attempts; i++) {
                String spelling = spelling(email, i);
                String fullName = "Racer " + i;
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    start.await();
                    return register(spelling, PASSWORD, fullName);
                }));
            }
            ready.await();
            start.countDown();   // every request is sent at once
        }

        List<HttpResponse<String>> responses = new ArrayList<>();
        for (Future<HttpResponse<String>> future : futures) {
            responses.add(future.get());
        }
        List<HttpResponse<String>> created = responses.stream().filter(response -> response.statusCode() == 201).toList();
        List<HttpResponse<String>> rejected = responses.stream().filter(response -> response.statusCode() != 201).toList();
        assertThat(created).as("exactly one registration succeeds").hasSize(1);
        assertThat(rejected).hasSize(attempts - 1).allSatisfy(RegistrationIT::assertDuplicate);
        // One row, and it's the winner's: the losers left nothing behind.
        assertThat(accountsWithEmail(email)).isEqualTo(1);
        Map<String, Object> winner = json(created.getFirst());
        assertThat(jdbc.queryForMap("SELECT id, full_name FROM app_user WHERE email = ?", email))
                .containsEntry("id", ((Number) winner.get("id")).longValue())
                .containsEntry("full_name", winner.get("fullName"));
        // Every attempt ran its INSERT, since even a rejected one uses up an identity value: PostgreSQL's
        // unique constraint decided all of them, not a check in Java.
        long idAfter = idOf(register(uniqueEmail(), PASSWORD, "After the race"));
        assertThat(idAfter - idBefore - 1).as("identity values used by the race").isEqualTo(attempts);
    }

    // ---- Rejected input ----

    @ParameterizedTest(name = "{0}")
    @MethodSource("invalidRegistrations")
    void invalidInputIsRejectedWith400AndCreatesNothing(String description, Map<String, Object> body, String field)
            throws Exception {
        HttpResponse<String> response = post(REGISTER, body, null);

        DocumentContext json = assertProblem(response, 400, "VALIDATION_FAILED", REGISTER);
        assertThat(json.read("$.fieldErrors[*].field", List.class)).containsOnly(field);
        if (body.get("password") instanceof String password) {
            assertThat(response.body()).doesNotContain(password);
        }
        if (body.get("email") instanceof String email) {
            assertThat(accountsWithEmail(email.strip().toLowerCase(Locale.ROOT))).isZero();
        }
    }

    static Stream<Arguments> invalidRegistrations() {
        return Stream.of(
                arguments("malformed email", body("not-an-email", PASSWORD, "Test Student"), "email"),
                arguments("missing email", Map.of("password", PASSWORD, "fullName", "Test Student"), "email"),
                arguments("password of 7 bytes", body(uniqueEmail(), "Short-7", "Test Student"), "password"),
                arguments("password of 75 bytes", body(uniqueEmail(), "密".repeat(25), "Test Student"), "password"),
                arguments("password with a line break", body(uniqueEmail(), "Passw0rd-1\n", "Test Student"), "password"),
                arguments("blank full name", body(uniqueEmail(), PASSWORD, "   "), "fullName"),
                arguments("full name of 101 characters", body(uniqueEmail(), PASSWORD, "n".repeat(101)), "fullName"));
    }

    @Test
    void aClientCannotRegisterAsAnAdministrator() throws Exception {
        String email = uniqueEmail();
        Map<String, Object> body = new LinkedHashMap<>(body(email, PASSWORD, "Mallory"));
        body.put("role", "ADMIN");

        HttpResponse<String> response = post(REGISTER, body, null);

        DocumentContext json = assertProblem(response, 400, "VALIDATION_FAILED", REGISTER);
        assertThat(json.read("$.fieldErrors", List.class)).containsExactly(
                Map.of("field", "role", "message", "can't be chosen: every registered account is a student"));
        assertThat(accountsWithEmail(email)).isZero();
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("membersThatAskForPrivileges")
    void noOtherMemberCanMakeTheAccountAnAdministrator(String member, Object value) throws Exception {
        // A member the request doesn't have is refused outright: it can neither reach the new account
        // nor be dropped without the client noticing. Names are matched exactly, so "Role" isn't "role".
        String email = uniqueEmail();
        Map<String, Object> body = new LinkedHashMap<>(body(email, PASSWORD, "Mallory"));
        body.put(member, value);

        HttpResponse<String> response = post(REGISTER, body, null);

        DocumentContext json = assertProblem(response, 400, "MALFORMED_REQUEST", REGISTER);
        assertThat(json.read("$.detail", String.class)).isEqualTo("Field '" + member + "' isn't recognized.");
        assertThat(accountsWithEmail(email)).isZero();
    }

    static Stream<Arguments> membersThatAskForPrivileges() {
        return Stream.of(
                arguments("Role", "ADMIN"),
                arguments("ROLE", "ADMIN"),
                arguments("roles", List.of("ADMIN")),
                arguments("authorities", List.of("ROLE_ADMIN")),
                arguments("admin", true),
                arguments("isAdmin", true));
    }

    // ---- Nothing secret leaks ----

    @Test
    void passwordsHashesAndEmailsReachNeitherResponsesNorLogs(CapturedOutput output) throws Exception {
        String email = uniqueEmail();
        HttpResponse<String> created = register(email, PASSWORD, "Test Student");
        HttpResponse<String> duplicate = register(email, PASSWORD, "Test Student");
        HttpResponse<String> invalid = register(uniqueEmail(), "Short-7", "Test Student");
        long id = idOf(created);
        String hash = storedHash(id);

        assertThat(List.of(created, duplicate, invalid)).allSatisfy(response -> assertThat(response.body())
                .doesNotContain(PASSWORD, "Short-7", hash, "$2a$")
                .doesNotContainIgnoringCase("password_hash"));
        assertThat(output.getAll())
                .as("the registration was logged, so the capture works")
                .contains("Registered student account " + id)
                .doesNotContain(PASSWORD, "Short-7", hash, email);
    }

    // ---- Access rules stay as they were ----

    @Test
    void aRegisteredStudentIsDeniedAdministrativeAccess() throws Exception {
        String email = uniqueEmail();
        idOf(register(email, PASSWORD, "Test Student"));
        String token = login(email, PASSWORD);

        assertThat(get(WHOAMI, token).statusCode()).isEqualTo(200);
        assertProblem(get(ADMIN_PROBE, token), 403, "ACCESS_DENIED", ADMIN_PROBE);
        assertProblem(get(ADMIN_SERVICE, token), 403, "ACCESS_DENIED", ADMIN_SERVICE);
        assertThat(get("/actuator/env", token).statusCode()).isEqualTo(403);
    }

    @Test
    void onlyThePostOfTheRegistrationIsPublic() throws Exception {
        HttpRequest put = HttpRequest.newBuilder(uri(REGISTER))
                .header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                .PUT(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body(uniqueEmail(), PASSWORD, "Test Student"))))
                .build();

        assertProblem(get(REGISTER, null), 401, "AUTHENTICATION_REQUIRED", REGISTER);
        assertProblem(http.send(put, HttpResponse.BodyHandlers.ofString()), 401, "AUTHENTICATION_REQUIRED", REGISTER);
        assertProblem(post(REGISTER + "/admin", body(uniqueEmail(), PASSWORD, "Test Student"), null),
                401, "AUTHENTICATION_REQUIRED", REGISTER + "/admin");
        assertProblem(get(USERS_ME, null), 401, "AUTHENTICATION_REQUIRED", USERS_ME);
    }

    @Test
    void aStaleTokenDoesNotBlockRegistration() throws Exception {
        HttpResponse<String> response = post(REGISTER, body(uniqueEmail(), PASSWORD, "Test Student"), "expired.or.garbage");

        assertThat(response.statusCode()).isEqualTo(201);
    }

    // ---- Authentication still holds for registered accounts ----

    @Test
    void aWrongPasswordIsStillRejected() throws Exception {
        String email = uniqueEmail();
        idOf(register(email, PASSWORD, "Test Student"));

        assertProblem(loginResponse(email, "Wrong-Passw0rd"), 401, "INVALID_CREDENTIALS", LOGIN);
    }

    @Test
    void aDisabledAccountCanNeitherLogInNorUseItsToken() throws Exception {
        String email = uniqueEmail();
        long id = idOf(register(email, PASSWORD, "Test Student"));
        String token = login(email, PASSWORD);

        jdbc.update("UPDATE app_user SET enabled = FALSE WHERE id = ?", id);

        assertProblem(loginResponse(email, PASSWORD), 401, "INVALID_CREDENTIALS", LOGIN);
        assertProblem(get(USERS_ME, token), 401, "INVALID_ACCESS_TOKEN", USERS_ME);
    }

    // ---- Helpers ----

    private static String uniqueEmail() {
        return "registrant-" + SEQUENCE.incrementAndGet() + "@example.com";
    }

    private static Map<String, Object> body(String email, String password, String fullName) {
        return Map.of("email", email, "password", password, "fullName", fullName);
    }

    /** The same address in another spelling: as is, upper-case, capitalized, or padded with whitespace. */
    private static String spelling(String email, int variant) {
        return switch (variant % 4) {
            case 0 -> email;
            case 1 -> email.toUpperCase(Locale.ROOT);
            case 2 -> capitalized(email);
            default -> "  " + email + " ";
        };
    }

    private static String capitalized(String email) {
        return Character.toUpperCase(email.charAt(0)) + email.substring(1);
    }

    private HttpResponse<String> register(String email, String password, String fullName) throws Exception {
        return post(REGISTER, body(email, password, fullName), null);
    }

    /** Logs in and returns the access token; the login must succeed. */
    private String login(String email, String password) throws Exception {
        HttpResponse<String> response = loginResponse(email, password);
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        return JsonPath.parse(response.body()).read("$.accessToken", String.class);
    }

    private HttpResponse<String> loginResponse(String email, String password) throws Exception {
        return post(LOGIN, Map.of("email", email, "password", password), null);
    }

    private HttpResponse<String> post(String path, Map<String, ?> body, String accessToken) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(uri(path))
                .header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)));
        if (accessToken != null) {
            request.header(HttpHeaders.AUTHORIZATION, "Bearer " + accessToken);
        }
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> get(String path, String accessToken) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(uri(path)).GET();
        if (accessToken != null) {
            request.header(HttpHeaders.AUTHORIZATION, "Bearer " + accessToken);
        }
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private URI uri(String path) {
        return URI.create("http://localhost:" + port + path);
    }

    /** The new account's id; the registration must have succeeded. */
    private static long idOf(HttpResponse<String> registration) {
        assertThat(registration.statusCode()).as(registration.body()).isEqualTo(201);
        return ((Number) json(registration).get("id")).longValue();
    }

    private String storedHash(long id) {
        return jdbc.queryForObject("SELECT password_hash FROM app_user WHERE id = ?", String.class, id);
    }

    private int accountsWithEmail(String normalizedEmail) {
        return jdbc.queryForObject("SELECT count(*) FROM app_user WHERE email = ?", Integer.class, normalizedEmail);
    }

    private static void assertDuplicate(HttpResponse<String> response) {
        DocumentContext json = assertProblem(response, 409, "DUPLICATE_EMAIL", REGISTER);
        assertThat(json.read("$.detail", String.class)).isEqualTo(DUPLICATE_DETAIL);
    }

    private static DocumentContext assertProblem(HttpResponse<String> response, int status, String code, String instance) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
        assertThat(MediaType.parseMediaType(contentType(response)).equalsTypeAndSubtype(MediaType.APPLICATION_PROBLEM_JSON))
                .isTrue();
        DocumentContext json = JsonPath.parse(response.body());
        assertThat(json.read("$.status", Integer.class)).isEqualTo(status);
        assertThat(json.read("$.code", String.class)).isEqualTo(code);
        assertThat(json.read("$.instance", String.class)).isEqualTo(instance);
        return json;
    }

    private static String contentType(HttpResponse<String> response) {
        return response.headers().firstValue(HttpHeaders.CONTENT_TYPE).orElseThrow();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> json(HttpResponse<String> response) {
        return JSON.readValue(response.body(), Map.class);
    }
}

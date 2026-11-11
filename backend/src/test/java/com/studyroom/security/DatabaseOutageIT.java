package com.studyroom.security;

import static com.studyroom.security.SecurityProbes.ADMIN_PROBE;
import static com.studyroom.security.SecurityProbes.ADMIN_SERVICE;
import static com.studyroom.security.SecurityProbes.WHOAMI;
import static org.assertj.core.api.Assertions.assertThat;

import com.jayway.jsonpath.DocumentContext;
import com.jayway.jsonpath.JsonPath;
import com.studyroom.common.error.GlobalExceptionHandler;
import com.studyroom.support.TestcontainersConfiguration;
import com.studyroom.user.TestUsers;
import com.studyroom.user.TestUsers.TestUser;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.annotation.DirtiesContext;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.json.JsonMapper;

/**
 * Authentication fails closed while PostgreSQL is down, over real HTTP: the test stops the database
 * container halfway through.
 *
 * <p>Once the database is gone, a valid token can't be checked against its account, so every
 * request it carries is denied with a 500, the same problem any unexpected server error gets. It's
 * never let through and never a 401, which would tell the client its token is bad.
 *
 * <p>The class has a context of its own, and so a container of its own. The connection timeout below
 * gives it a configuration no other test class shares, and {@link DirtiesContext} closes it
 * afterwards, so no other test can be handed a context whose database is gone. The short timeout
 * also makes each request fail within a second once the database has stopped.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "spring.datasource.hikari.connection-timeout=1000")
@Import({TestcontainersConfiguration.class, TestUsers.class, SecurityProbes.class})
@DirtiesContext
class DatabaseOutageIT {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String USERS_ME = "/api/v1/users/me";
    private static final String LOGIN = "/api/v1/auth/login";

    @LocalServerPort
    private int port;

    @Autowired
    private TestUsers testUsers;

    @Autowired
    private PostgreSQLContainer postgres;

    private final HttpClient http = HttpClient.newHttpClient();

    @Test
    void whileTheDatabaseIsDownNoTokenGrantsAccess() throws Exception {
        TestUser admin = testUsers.admin();
        HttpResponse<String> login = login(admin);
        assertThat(login.statusCode()).as(login.body()).isEqualTo(200);
        String token = JsonPath.parse(login.body()).read("$.accessToken", String.class);
        assertThat(get(ADMIN_PROBE, token).statusCode()).as("with the database up").isEqualTo(200);

        postgres.stop();
        assertThat(get("/actuator/health", null).statusCode()).as("the application sees the outage").isEqualTo(503);

        // A valid admin token is denied everywhere: the account can't be checked.
        for (String path : List.of(WHOAMI, ADMIN_PROBE, ADMIN_SERVICE, USERS_ME)) {
            assertServerError(get(path, token), path);
        }
        // A login can't be checked either. It's a server error, never INVALID_CREDENTIALS.
        assertServerError(login(admin), LOGIN);
        // A request without a token is still asked to authenticate; turning it away needs no lookup.
        HttpResponse<String> anonymous = get(WHOAMI, null);
        assertThat(anonymous.statusCode()).isEqualTo(401);
        assertThat(JsonPath.parse(anonymous.body()).read("$.code", String.class)).isEqualTo("AUTHENTICATION_REQUIRED");
    }

    // ---- Helpers ----

    private static void assertServerError(HttpResponse<String> response, String path) {
        assertThat(response.statusCode()).as(path + ": " + response.body()).isEqualTo(500);
        assertThat(response.headers().firstValue(HttpHeaders.CONTENT_TYPE)).hasValueSatisfying(type ->
                assertThat(MediaType.parseMediaType(type).equalsTypeAndSubtype(MediaType.APPLICATION_PROBLEM_JSON)).isTrue());
        DocumentContext json = JsonPath.parse(response.body());
        assertThat(json.read("$.code", String.class)).isEqualTo("INTERNAL_SERVER_ERROR");
        assertThat(json.read("$.detail", String.class)).isEqualTo(GlobalExceptionHandler.UNEXPECTED_DETAIL);
        assertThat(json.read("$.instance", String.class)).isEqualTo(path);
        assertThat(response.headers().firstValue(HttpHeaders.WWW_AUTHENTICATE)).as("no challenge").isEmpty();
        assertThat(response.body())
                .as("no internals, and nothing the probe would have answered")
                .doesNotContain("Hikari", "Connection", "JDBC", "SQL", "Exception", "admin work done", "\"role\"");
    }

    private HttpResponse<String> login(TestUser user) throws Exception {
        String body = JSON.writeValueAsString(Map.of("email", user.email(), "password", user.password()));
        HttpRequest request = HttpRequest.newBuilder(uri(LOGIN))
                .header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
        return http.send(request, HttpResponse.BodyHandlers.ofString());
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
}

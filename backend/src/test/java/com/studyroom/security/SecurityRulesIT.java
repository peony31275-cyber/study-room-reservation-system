package com.studyroom.security;

import static org.assertj.core.api.Assertions.assertThat;

import com.jayway.jsonpath.DocumentContext;
import com.jayway.jsonpath.JsonPath;
import com.studyroom.support.TestJwts;
import com.studyroom.support.TestcontainersConfiguration;
import com.studyroom.user.Role;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Service;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * The HTTP security rules over real HTTP, against the complete application and a real PostgreSQL
 * container: which endpoints are public, how anonymous and invalid requests are answered, and what
 * each role may do.
 *
 * <p>Endpoints that don't exist yet stand in as test-only probes nested here: an admin endpoint, an
 * authenticated one, and one calling a {@code @PreAuthorize} service. No other context contains
 * them. Every request uses the default configuration, in which the API docs are off.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({TestcontainersConfiguration.class, SecurityRulesIT.ProbeController.class, SecurityRulesIT.AdminOnlyService.class})
class SecurityRulesIT {

    @LocalServerPort
    private int port;

    @Autowired
    private TokenService tokens;

    @Autowired
    private JwtProperties jwtProperties;

    @Autowired
    private Clock clock;

    private final HttpClient http = HttpClient.newHttpClient();

    // ---- Public endpoints ----

    @ParameterizedTest
    @ValueSource(strings = {"/actuator/health", "/actuator/health/liveness", "/actuator/health/readiness"})
    void healthEndpointsArePublic(String path) throws Exception {
        assertThat(get(path, null).statusCode()).isEqualTo(200);
    }

    // ---- Everything else needs a token ----

    @ParameterizedTest
    @ValueSource(strings = {"/api/v1/users/me", "/api/v1/no-such-endpoint", "/api/v1/admin/test-probe",
            "/not-an-api-path", "/error"})
    void anonymousRequestsAreAskedToAuthenticate(String path) throws Exception {
        HttpResponse<String> response = get(path, null);

        assertProblem(response, 401, "AUTHENTICATION_REQUIRED", path);
        assertThat(response.headers().firstValue(HttpHeaders.WWW_AUTHENTICATE)).hasValue("Bearer");
    }

    @Test
    void aTokenInTheQueryStringIsIgnored() throws Exception {
        String token = tokens.issue(1, Role.STUDENT).value();

        HttpResponse<String> response = get("/api/v1/test-probe/whoami?access_token=" + token, null);

        assertProblem(response, 401, "AUTHENTICATION_REQUIRED", "/api/v1/test-probe/whoami");
    }

    @Test
    void otherAuthorizationSchemesAreNotAccepted() throws Exception {
        HttpResponse<String> response = send(request("/api/v1/test-probe/whoami")
                .header(HttpHeaders.AUTHORIZATION, "Basic c3R1ZGVudDpwYXNzd29yZA=="));

        assertProblem(response, 401, "AUTHENTICATION_REQUIRED", "/api/v1/test-probe/whoami");
    }

    // ---- Invalid tokens ----

    @Test
    void aMalformedTokenIsRejected() throws Exception {
        assertInvalidToken("not-a-jwt");
    }

    @Test
    void anExpiredTokenIsRejected() throws Exception {
        Map<String, Object> claims = TestJwts.validClaims(jwtProperties.issuer(), clock.instant().minus(Duration.ofHours(2)));
        assertThat(Instant.ofEpochSecond((Long) claims.get("exp"))).isBefore(clock.instant());

        assertInvalidToken(TestJwts.hs256(claims, signingKey()));
    }

    @Test
    void aTokenSignedWithAnotherKeyIsRejected() throws Exception {
        byte[] otherKey = new byte[32];
        new SecureRandom().nextBytes(otherKey);

        assertInvalidToken(TestJwts.hs256(TestJwts.validClaims(jwtProperties.issuer(), clock.instant()), otherKey));
    }

    @Test
    void anUnsignedTokenIsRejected() throws Exception {
        assertInvalidToken(TestJwts.unsigned(TestJwts.validClaims(jwtProperties.issuer(), clock.instant())));
    }

    @Test
    void aStudentCannotPromoteThemselvesByEditingTheirToken() throws Exception {
        String studentToken = tokens.issue(1, Role.STUDENT).value();
        Map<String, Object> claims = TestJwts.payload(studentToken);
        claims.put("role", "ADMIN");

        assertInvalidToken(TestJwts.withPayload(studentToken, claims), "/api/v1/admin/test-probe");
    }

    // ---- Roles ----

    @Test
    void bothRolesCanUseAuthenticatedEndpoints() throws Exception {
        for (Role role : Role.values()) {
            HttpResponse<String> response = get("/api/v1/test-probe/whoami", tokens.issue(7, role).value());

            assertThat(response.statusCode()).isEqualTo(200);
            assertThat(JsonPath.parse(response.body()).read("$", Map.class))
                    .isEqualTo(Map.of("id", 7, "role", role.name()));
        }
    }

    @Test
    void aStudentIsDeniedAdminEndpoints() throws Exception {
        HttpResponse<String> response = get("/api/v1/admin/test-probe", tokens.issue(1, Role.STUDENT).value());

        assertProblem(response, 403, "ACCESS_DENIED", "/api/v1/admin/test-probe");
        assertThat(response.headers().firstValue(HttpHeaders.WWW_AUTHENTICATE))
                .hasValue("Bearer error=\"insufficient_scope\"");
    }

    @Test
    void anAdminCanUseAdminEndpoints() throws Exception {
        HttpResponse<String> response = get("/api/v1/admin/test-probe", tokens.issue(2, Role.ADMIN).value());

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(JsonPath.parse(response.body()).read("$.role", String.class)).isEqualTo("ADMIN");
    }

    @Test
    void methodSecurityDeniesAStudentWith403NotA500() throws Exception {
        HttpResponse<String> response = get("/api/v1/test-probe/admin-service", tokens.issue(1, Role.STUDENT).value());

        assertProblem(response, 403, "ACCESS_DENIED", "/api/v1/test-probe/admin-service");
    }

    @Test
    void methodSecurityAllowsAnAdmin() throws Exception {
        HttpResponse<String> response = get("/api/v1/test-probe/admin-service", tokens.issue(2, Role.ADMIN).value());

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(JsonPath.parse(response.body()).read("$.result", String.class)).isEqualTo("admin work done");
    }

    // ---- Management endpoints and API docs ----

    @ParameterizedTest
    @ValueSource(strings = {"/actuator/env", "/actuator/beans", "/actuator/configprops", "/actuator/loggers",
            "/actuator/heapdump", "/actuator/threaddump"})
    void managementEndpointsBeyondHealthAreNeitherPublicNorExposed(String path) throws Exception {
        assertThat(get(path, null).statusCode()).as("anonymous").isEqualTo(401);
        assertThat(get(path, tokens.issue(1, Role.STUDENT).value()).statusCode()).as("student").isEqualTo(403);
        assertThat(get(path, tokens.issue(2, Role.ADMIN).value()).statusCode()).as("admin: not exposed").isEqualTo(404);
    }

    @Test
    void theActuatorIndexIsForAdminsOnly() throws Exception {
        assertThat(get("/actuator", null).statusCode()).isEqualTo(401);
        assertThat(get("/actuator", tokens.issue(1, Role.STUDENT).value()).statusCode()).isEqualTo(403);
    }

    @ParameterizedTest
    @ValueSource(strings = {"/v3/api-docs", "/swagger-ui.html", "/swagger-ui/index.html"})
    void apiDocsAreNeitherPublicNorServedByDefault(String path) throws Exception {
        assertThat(get(path, null).statusCode()).as("anonymous").isEqualTo(401);
        assertThat(get(path, tokens.issue(2, Role.ADMIN).value()).statusCode()).as("admin: docs are off").isEqualTo(404);
    }

    // ---- Statelessness and default headers ----

    @Test
    void noResponseCreatesASession() throws Exception {
        String token = tokens.issue(1, Role.STUDENT).value();

        List<HttpResponse<String>> responses = List.of(
                get("/api/v1/test-probe/whoami", token),     // 200
                get("/api/v1/users/me", null),                 // 401
                get("/api/v1/admin/test-probe", token));     // 403

        assertThat(responses).allSatisfy(response ->
                assertThat(response.headers().firstValue(HttpHeaders.SET_COOKIE)).isEmpty());
    }

    @Test
    void springSecuritysDefaultHeadersAreKept() throws Exception {
        HttpResponse<String> response = get("/api/v1/test-probe/whoami", tokens.issue(1, Role.STUDENT).value());

        assertThat(response.headers().firstValue("X-Content-Type-Options")).hasValue("nosniff");
        assertThat(response.headers().firstValue("X-Frame-Options")).hasValue("DENY");
        assertThat(response.headers().firstValue(HttpHeaders.CACHE_CONTROL)).hasValueSatisfying(
                value -> assertThat(value).contains("no-store"));
    }

    // ---- Helpers ----

    private void assertInvalidToken(String token) throws Exception {
        assertInvalidToken(token, "/api/v1/test-probe/whoami");
    }

    private void assertInvalidToken(String token, String path) throws Exception {
        HttpResponse<String> response = get(path, token);

        DocumentContext json = assertProblem(response, 401, "INVALID_ACCESS_TOKEN", path);
        assertThat(json.read("$.detail", String.class)).isEqualTo(ProblemAuthenticationEntryPoint.INVALID_TOKEN_DETAIL);
        assertThat(response.headers().firstValue(HttpHeaders.WWW_AUTHENTICATE))
                .hasValue("Bearer error=\"invalid_token\"");
    }

    /** Asserts a problem document with this API's members; returns its JSON. */
    private static DocumentContext assertProblem(HttpResponse<String> response, int status, String code, String instance) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
        assertThat(response.headers().firstValue(HttpHeaders.CONTENT_TYPE)).hasValueSatisfying(type ->
                assertThat(MediaType.parseMediaType(type).equalsTypeAndSubtype(MediaType.APPLICATION_PROBLEM_JSON)).isTrue());
        DocumentContext json = JsonPath.parse(response.body());
        assertThat(json.read("$.status", Integer.class)).isEqualTo(status);
        assertThat(json.read("$.code", String.class)).isEqualTo(code);
        assertThat(json.read("$.instance", String.class)).isEqualTo(instance);
        assertThat(json.read("$.type", String.class)).isEqualTo("about:blank");
        assertThat(json.read("$.timestamp", String.class)).isNotBlank();
        return json;
    }

    private byte[] signingKey() {
        return jwtProperties.signingKey().getEncoded();
    }

    private HttpResponse<String> get(String path, String accessToken) throws Exception {
        HttpRequest.Builder request = request(path);
        if (accessToken != null) {
            request.header(HttpHeaders.AUTHORIZATION, "Bearer " + accessToken);
        }
        return send(request);
    }

    private HttpRequest.Builder request(String path) {
        return HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).GET();
    }

    private HttpResponse<String> send(HttpRequest.Builder request) throws Exception {
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    /** Test-only endpoints for rules that no production endpoint exercises yet. */
    @RestController
    static class ProbeController {

        private final AdminOnlyService adminOnly;

        ProbeController(AdminOnlyService adminOnly) {
            this.adminOnly = adminOnly;
        }

        @GetMapping("/api/v1/test-probe/whoami")
        Map<String, Object> whoAmI(CurrentUser user) {
            return Map.of("id", user.id(), "role", user.role().name());
        }

        @GetMapping("/api/v1/admin/test-probe")
        Map<String, Object> adminProbe(CurrentUser user) {
            return Map.of("id", user.id(), "role", user.role().name());
        }

        /** Open to any authenticated user by URL; the service's method security decides. */
        @GetMapping("/api/v1/test-probe/admin-service")
        Map<String, String> adminService() {
            return Map.of("result", adminOnly.run());
        }
    }

    /** Stands in for a future administrative service. */
    @Service
    static class AdminOnlyService {

        @PreAuthorize("hasRole('ADMIN')")
        public String run() {
            return "admin work done";
        }
    }
}

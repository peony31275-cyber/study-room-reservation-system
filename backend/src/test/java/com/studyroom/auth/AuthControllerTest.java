package com.studyroom.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.params.provider.Arguments.arguments;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.jayway.jsonpath.DocumentContext;
import com.jayway.jsonpath.JsonPath;
import com.studyroom.security.AccessToken;
import com.studyroom.security.JwtConfig;
import com.studyroom.security.SecurityConfig;
import com.studyroom.support.TestClockConfiguration;
import com.studyroom.user.Role;
import com.studyroom.user.UserAccount;
import com.studyroom.user.UserService;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.stream.Stream;
import org.hibernate.exception.ConstraintViolationException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.postgresql.util.PSQLException;
import org.postgresql.util.ServerErrorMessage;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.logging.LogLevel;
import org.springframework.boot.logging.LoggingSystem;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import tools.jackson.databind.json.JsonMapper;

/**
 * The login and registration endpoints in a web slice, with the application's real security
 * configuration: both are public, need no CSRF token and validate their input. The login marks its
 * response as not cacheable; the registration answers 201 with the account and nothing else.
 */
@WebMvcTest(controllers = AuthController.class)
@Import({SecurityConfig.class, JwtConfig.class, TestClockConfiguration.class})
@ExtendWith(OutputCaptureExtension.class)
class AuthControllerTest {

    private static final String LOGIN = "/api/v1/auth/login";
    private static final String REGISTER = "/api/v1/auth/register";
    private static final JsonMapper JSON = JsonMapper.builder().build();

    /** The password of the registration requests below; no response may echo it. */
    private static final String SECRET = "Secret-Passw0rd-1";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private LoggingSystem loggingSystem;

    @MockitoBean
    private AuthService authService;

    @MockitoBean
    private RegistrationService registrationService;

    /**
     * Needed by the security configuration, which loads the account of every bearer token. The
     * login and the registration read no token, so they never call this mock.
     */
    @MockitoBean
    private UserService users;

    @Test
    void aSuccessfulLoginReturnsTheTokenAndForbidsCaching() throws Exception {
        when(authService.login("student@example.com", "correct-password")).thenReturn(token());

        MockHttpServletResponse response = login("{\"email\": \"student@example.com\", \"password\": \"correct-password\"}");

        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(MediaType.parseMediaType(response.getContentType()).isCompatibleWith(MediaType.APPLICATION_JSON)).isTrue();
        assertThat(JsonPath.parse(body(response)).read("$", Map.class)).isEqualTo(Map.of(
                "accessToken", "header.payload.signature",
                "tokenType", "Bearer",
                "expiresIn", 3600));
        assertThat(response.getHeader(HttpHeaders.CACHE_CONTROL)).isEqualTo("no-store");
        assertThat(response.getHeader(HttpHeaders.PRAGMA)).isEqualTo("no-cache");
        assertThat(response.getHeader(HttpHeaders.SET_COOKIE)).isNull();
    }

    @Test
    void aStaleTokenSentWithTheLoginIsIgnored() throws Exception {
        when(authService.login("student@example.com", "correct-password")).thenReturn(token());

        MockHttpServletResponse response = mockMvc.perform(request(
                        "{\"email\": \"student@example.com\", \"password\": \"correct-password\"}")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer an.expired.or-garbage-token"))
                .andReturn().getResponse();

        assertThat(response.getStatus()).isEqualTo(200);
    }

    @Test
    void rejectedCredentialsReturn401InvalidCredentials() throws Exception {
        when(authService.login("student@example.com", "wrong-password")).thenThrow(new InvalidCredentialsException());

        MockHttpServletResponse response = login("{\"email\": \"student@example.com\", \"password\": \"wrong-password\"}");

        assertThat(response.getStatus()).isEqualTo(401);
        assertThat(MediaType.parseMediaType(response.getContentType()).equalsTypeAndSubtype(MediaType.APPLICATION_PROBLEM_JSON)).isTrue();
        DocumentContext json = JsonPath.parse(body(response));
        assertThat(json.read("$.code", String.class)).isEqualTo("INVALID_CREDENTIALS");
        assertThat(json.read("$.detail", String.class)).isEqualTo(InvalidCredentialsException.DETAIL);
        assertThat(json.read("$.instance", String.class)).isEqualTo(LOGIN);
        // The login doesn't use HTTP authentication, so it sends no challenge.
        assertThat(response.getHeader(HttpHeaders.WWW_AUTHENTICATE)).isNull();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"password\": \"secret-password-1\"}",
            "{\"email\": \"\", \"password\": \"secret-password-1\"}",
            "{\"email\": \"student@example.com\"}",
            "{\"email\": \"student@example.com\", \"password\": \"   \"}"})
    void anIncompleteLoginIsRejectedWithoutEchoingThePassword(String requestBody) throws Exception {
        MockHttpServletResponse response = login(requestBody);

        assertThat(response.getStatus()).isEqualTo(400);
        DocumentContext json = JsonPath.parse(body(response));
        assertThat(json.read("$.code", String.class)).isEqualTo("VALIDATION_FAILED");
        assertThat(json.read("$.fieldErrors", List.class)).isNotEmpty();
        assertThat(body(response)).doesNotContain("secret-password-1");
        verify(authService, never()).login(anyString(), anyString());
    }

    @Test
    void malformedJsonIsRejected() throws Exception {
        MockHttpServletResponse response = login("{\"email\": ");

        assertThat(response.getStatus()).isEqualTo(400);
        assertThat(JsonPath.parse(body(response)).read("$.code", String.class)).isEqualTo("MALFORMED_REQUEST");
    }

    @ParameterizedTest
    @ValueSource(strings = {"role", "rememberMe", "Email", "username"})
    void aLoginWithAMemberItDoesntHaveIsRejectedBeforeTheCredentialsAreChecked(String member) throws Exception {
        MockHttpServletResponse response = login(
                "{\"email\": \"student@example.com\", \"password\": \"secret-password-1\", \"" + member + "\": \"ADMIN\"}");

        assertThat(response.getStatus()).isEqualTo(400);
        DocumentContext json = JsonPath.parse(body(response));
        assertThat(json.read("$.code", String.class)).isEqualTo("MALFORMED_REQUEST");
        assertThat(json.read("$.detail", String.class)).isEqualTo("Field '" + member + "' isn't recognized.");
        assertThat(body(response)).doesNotContain("secret-password-1", "ADMIN");
        verify(authService, never()).login(anyString(), anyString());
    }

    // ---- Registration ----

    @Test
    void aValidRegistrationReturns201WithTheNewAccountAndNothingElse() throws Exception {
        // The service receives the normalized email and trimmed name, and the password exactly as sent.
        when(registrationService.register("new.student@example.com", "Example Passw0rd ", "New Student"))
                .thenReturn(new UserAccount(7, "new.student@example.com", "New Student", Role.STUDENT));

        MockHttpServletResponse response = register(Map.of(
                "email", "  New.Student@Example.COM ", "password", "Example Passw0rd ", "fullName", "  New Student  "));

        assertThat(response.getStatus()).isEqualTo(201);
        assertThat(MediaType.parseMediaType(response.getContentType()).isCompatibleWith(MediaType.APPLICATION_JSON)).isTrue();
        assertThat(JsonPath.parse(body(response)).read("$", Map.class)).isEqualTo(Map.of(
                "id", 7, "email", "new.student@example.com", "fullName", "New Student", "role", "STUDENT"));
        assertThat(response.getHeader(HttpHeaders.SET_COOKIE)).isNull();
        // Registering doesn't log the user in.
        verify(authService, never()).login(anyString(), anyString());
    }

    @Test
    void registrationIsPublicAndIgnoresAStaleToken() throws Exception {
        when(registrationService.register(anyString(), anyString(), anyString()))
                .thenReturn(new UserAccount(7, "student@example.com", "Test Student", Role.STUDENT));

        MockHttpServletResponse response = mockMvc.perform(registration(validRegistration())
                        .header(HttpHeaders.AUTHORIZATION, "Bearer an.expired.or-garbage-token"))
                .andReturn().getResponse();

        assertThat(response.getStatus()).isEqualTo(201);
        verifyNoInteractions(users);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("invalidRegistrations")
    void anInvalidRegistrationIs400ValidationFailedAndNeverReachesTheService(String field, Map<String, Object> request)
            throws Exception {
        MockHttpServletResponse response = register(request);

        assertThat(response.getStatus()).isEqualTo(400);
        DocumentContext json = JsonPath.parse(body(response));
        assertThat(json.read("$.code", String.class)).isEqualTo("VALIDATION_FAILED");
        assertThat(json.read("$.fieldErrors[*].field", List.class)).containsOnly(field);
        assertThat(body(response)).doesNotContain(SECRET, "Short-7", "x".repeat(73));
        verifyNoInteractions(registrationService);
    }

    static Stream<Arguments> invalidRegistrations() {
        return Stream.of(
                arguments("email", Map.of("password", SECRET, "fullName", "New Student")),
                arguments("email", Map.of("email", "not-an-email", "password", SECRET, "fullName", "New Student")),
                arguments("password", Map.of("email", "student@example.com", "fullName", "New Student")),
                arguments("password", Map.of("email", "student@example.com", "password", "Short-7", "fullName", "New Student")),
                arguments("password", Map.of("email", "student@example.com", "password", "x".repeat(73), "fullName", "New Student")),
                arguments("fullName", Map.of("email", "student@example.com", "password", SECRET, "fullName", "   ")),
                arguments("fullName", Map.of("email", "student@example.com", "password", SECRET, "fullName", "n".repeat(101))));
    }

    @Test
    void aRegistrationThatAsksForTheAdminRoleIsRejected() throws Exception {
        MockHttpServletResponse response = register(Map.of(
                "email", "student@example.com", "password", SECRET, "fullName", "New Student", "role", "ADMIN"));

        assertThat(response.getStatus()).isEqualTo(400);
        assertThat(JsonPath.parse(body(response)).read("$.fieldErrors", List.class)).containsExactly(
                Map.of("field", "role", "message", "can't be chosen: every registered account is a student"));
        verifyNoInteractions(registrationService);
    }

    @Test
    void aRegistrationThatSetsTheEnabledFlagIsRejected() throws Exception {
        MockHttpServletResponse response = register(Map.of(
                "email", "student@example.com", "password", SECRET, "fullName", "New Student", "enabled", true));

        assertThat(response.getStatus()).isEqualTo(400);
        assertThat(JsonPath.parse(body(response)).read("$.fieldErrors", List.class)).containsExactly(
                Map.of("field", "enabled", "message", "can't be chosen: new accounts are always enabled"));
        verifyNoInteractions(registrationService);
    }

    @ParameterizedTest
    @ValueSource(strings = {"Role", "roles", "isAdmin", "authorities", "emailAddress", "full_name"})
    void aRegistrationWithAMemberItDoesntHaveIsRejectedBeforeAnyRuleIsChecked(String member) throws Exception {
        Map<String, Object> request = new LinkedHashMap<>(validRegistration());
        request.put(member, "ADMIN");

        MockHttpServletResponse response = register(request);

        assertThat(response.getStatus()).isEqualTo(400);
        DocumentContext json = JsonPath.parse(body(response));
        assertThat(json.read("$.code", String.class)).isEqualTo("MALFORMED_REQUEST");
        assertThat(json.read("$.detail", String.class)).isEqualTo("Field '" + member + "' isn't recognized.");
        assertThat(body(response)).doesNotContain(SECRET, "ADMIN");
        verifyNoInteractions(registrationService);
    }

    @Test
    void aDuplicateEmailIs409DuplicateEmailWithoutDatabaseDetails() throws Exception {
        when(registrationService.register(anyString(), anyString(), anyString())).thenThrow(duplicateEmail());

        MockHttpServletResponse response = register(validRegistration());

        assertThat(response.getStatus()).isEqualTo(409);
        DocumentContext json = JsonPath.parse(body(response));
        assertThat(json.read("$.code", String.class)).isEqualTo("DUPLICATE_EMAIL");
        assertThat(json.read("$.detail", String.class)).isEqualTo("An account with this email address already exists.");
        assertThat(body(response)).doesNotContain("app_user_email_unique", "Key (email)", "duplicate key", "insert");
    }

    @Test
    void registrationRejectsMalformedJsonAndOtherMediaTypes() throws Exception {
        MockHttpServletResponse malformed = mockMvc.perform(MockMvcRequestBuilders.post(REGISTER)
                .contentType(MediaType.APPLICATION_JSON).content("{\"email\": ")).andReturn().getResponse();
        MockHttpServletResponse plainText = mockMvc.perform(MockMvcRequestBuilders.post(REGISTER)
                .contentType(MediaType.TEXT_PLAIN).content("student@example.com")).andReturn().getResponse();

        assertThat(malformed.getStatus()).isEqualTo(400);
        assertThat(JsonPath.parse(body(malformed)).read("$.code", String.class)).isEqualTo("MALFORMED_REQUEST");
        assertThat(plainText.getStatus()).isEqualTo(415);
        assertThat(JsonPath.parse(body(plainText)).read("$.code", String.class)).isEqualTo("UNSUPPORTED_MEDIA_TYPE");
        verifyNoInteractions(registrationService);
    }

    // ---- Passwords stay out of the logs ----

    @Test
    void rejectedPasswordsStayOutOfTheLogsEvenWithDebugLoggingForSpringWeb(CapturedOutput output) throws Exception {
        // At debug level, Spring MVC's exception resolver would log validation failures with the
        // rejected values. application.yml pins that one logger to info.
        loggingSystem.setLogLevel("org.springframework.web", LogLevel.DEBUG);
        try {
            String loginPassword = "Login-Canary-" + "x".repeat(120);   // longer than the login's 128-character limit
            String shortPassword = "C@nary7";
            String longPassword = "Register-Canary-" + "y".repeat(60);
            String unreadPassword = "Unread-Canary-Passw0rd";          // in a body refused for an unknown member

            login("{\"email\": \"student@example.com\", \"password\": \"" + loginPassword + "\"}");
            register(Map.of("email", "student@example.com", "password", shortPassword, "fullName", "New Student"));
            register(Map.of("email", "student@example.com", "password", longPassword, "fullName", "New Student"));
            login("{\"email\": \"student@example.com\", \"password\": \"" + unreadPassword + "\", \"rememberMe\": true}");

            assertThat(output.getAll())
                    .as("debug logging for Spring MVC is on")
                    .contains("HttpEntityMethodProcessor")
                    // Spring logs each request body it reads with toString(), which the DTOs redact.
                    .contains("RegistrationRequest[email=<redacted>, password=<redacted>, fullName=<redacted>]")
                    .doesNotContain(loginPassword, shortPassword, longPassword, unreadPassword);
        } finally {
            loggingSystem.setLogLevel("org.springframework.web", null);
        }
    }

    // ---- Helpers ----

    private MockHttpServletResponse login(String json) throws Exception {
        return mockMvc.perform(request(json)).andReturn().getResponse();
    }

    private MockHttpServletResponse register(Map<String, Object> body) throws Exception {
        return mockMvc.perform(registration(body)).andReturn().getResponse();
    }

    private static MockHttpServletRequestBuilder registration(Map<String, Object> body) {
        return MockMvcRequestBuilders.post(REGISTER).contentType(MediaType.APPLICATION_JSON)
                .content(JSON.writeValueAsString(body));
    }

    private static Map<String, Object> validRegistration() {
        return Map.of("email", "student@example.com", "password", SECRET, "fullName", "Test Student");
    }

    /** What the repository throws for a duplicate email: Spring's, wrapping Hibernate's, wrapping the driver's. */
    private static DataIntegrityViolationException duplicateEmail() {
        PSQLException driverError = new PSQLException(new ServerErrorMessage(
                "SERROR\0VERROR\0C23505\0Mduplicate key value violates unique constraint \"app_user_email_unique\"\0"
                        + "DKey (email)=(student@example.com) already exists.\0napp_user_email_unique\0"));
        return new DataIntegrityViolationException("could not execute statement",
                new ConstraintViolationException("could not execute statement", driverError,
                        "insert into app_user (email) values (?)", "app_user_email_unique"));
    }

    private static MockHttpServletRequestBuilder request(String json) {
        return MockMvcRequestBuilders.post(LOGIN).contentType(MediaType.APPLICATION_JSON).content(json);
    }

    private static AccessToken token() {
        return new AccessToken("header.payload.signature",
                Instant.parse("2026-11-10T15:30:00Z"), Instant.parse("2026-11-10T16:30:00Z"));
    }

    private static String body(MockHttpServletResponse response) throws Exception {
        return response.getContentAsString(StandardCharsets.UTF_8);
    }
}

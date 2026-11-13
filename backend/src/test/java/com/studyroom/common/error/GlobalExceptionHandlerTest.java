package com.studyroom.common.error;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.jayway.jsonpath.DocumentContext;
import com.jayway.jsonpath.JsonPath;
import com.studyroom.room.Amenity;
import com.studyroom.room.Room;
import com.studyroom.support.TestClockConfiguration;
import jakarta.servlet.ServletException;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.nio.charset.StandardCharsets;
import java.sql.SQLTransientConnectionException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.hibernate.exception.JDBCConnectionException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.postgresql.util.PSQLException;
import org.postgresql.util.PSQLState;
import org.postgresql.util.ServerErrorMessage;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.AuthenticationCredentialsNotFoundException;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * {@link GlobalExceptionHandler} over HTTP, in a web slice with a test-only controller.
 *
 * <p>The controller is nested in this test class, so component scanning ignores it everywhere
 * else, and {@code @Import} registers it only here. No production endpoint exists for these tests.
 *
 * <p>The security filters are left out ({@code addFilters = false}): this test is about Spring
 * MVC's error handling. Security has its own tests, including problem responses for 401 and 403.
 */
@WebMvcTest(controllers = GlobalExceptionHandlerTest.ProbeController.class)
@AutoConfigureMockMvc(addFilters = false)
@Import({GlobalExceptionHandlerTest.ProbeController.class, TestClockConfiguration.class})
class GlobalExceptionHandlerTest {

    /** The test clock's instant, truncated to milliseconds. */
    private static final String EXPECTED_TIMESTAMP = "2026-11-10T15:30:00.123Z";

    @Autowired
    private MockMvc mockMvc;

    // ---- Validation ----

    @Test
    void invalidRequestBodyFieldsReturn400WithSortedFieldErrors() throws Exception {
        MockHttpServletResponse response = postJson("/test/errors/registrations",
                "{\"email\": \"not-an-email\", \"password\": \"hunter2\", \"fullName\": \"  \"}");

        DocumentContext json = assertProblem(response, HttpStatus.BAD_REQUEST, ErrorCode.VALIDATION_FAILED,
                "/test/errors/registrations");
        assertThat(json.read("$.detail", String.class)).isEqualTo("Request validation failed.");
        assertThat(json.read("$.fieldErrors", List.class)).containsExactly(
                Map.of("field", "email", "message", "must be a well-formed email address"),
                Map.of("field", "fullName", "message", "must not be blank"),
                Map.of("field", "password", "message", "size must be between 8 and 72"));
        assertThat(body(response)).as("the rejected password is never echoed").doesNotContain("hunter2");
    }

    @Test
    void validationMessagesAreEnglishWhateverTheClientsLanguage() throws Exception {
        MockHttpServletResponse response = mockMvc.perform(MockMvcRequestBuilders.post("/test/errors/registrations")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header(HttpHeaders.ACCEPT_LANGUAGE, "zh-CN,zh;q=0.9")
                        .content("{\"email\": \"student@example.com\", \"password\": \"long-enough\", \"fullName\": \"\"}"))
                .andReturn().getResponse();

        DocumentContext json = assertProblem(response, HttpStatus.BAD_REQUEST, ErrorCode.VALIDATION_FAILED,
                "/test/errors/registrations");
        assertThat(json.read("$.fieldErrors", List.class))
                .containsExactly(Map.of("field", "fullName", "message", "must not be blank"));
    }

    @Test
    void anOutOfRangeParameterReturns400WithFieldErrors() throws Exception {
        MockHttpServletResponse response = get("/test/errors/sizes?size=0");

        DocumentContext json = assertProblem(response, HttpStatus.BAD_REQUEST, ErrorCode.VALIDATION_FAILED,
                "/test/errors/sizes");
        assertThat(json.read("$.fieldErrors", List.class))
                .containsExactly(Map.of("field", "size", "message", "must be greater than or equal to 1"));
    }

    // ---- Malformed requests and parameters ----

    @Test
    void malformedJsonReturns400WithoutParserDetails() throws Exception {
        MockHttpServletResponse response = postJson("/test/errors/registrations", "{\"email\": ");

        DocumentContext json = assertProblem(response, HttpStatus.BAD_REQUEST, ErrorCode.MALFORMED_REQUEST,
                "/test/errors/registrations");
        assertThat(json.read("$.detail", String.class)).isEqualTo("The request body is missing or isn't valid JSON.");
        assertThat(body(response)).doesNotContain("Unexpected", "line:", "column:", "jackson", "JSON parse error");
    }

    @Test
    void aMissingRequestBodyReturns400() throws Exception {
        MockHttpServletResponse response = postJson("/test/errors/registrations", "");

        assertProblem(response, HttpStatus.BAD_REQUEST, ErrorCode.MALFORMED_REQUEST, "/test/errors/registrations");
    }

    @Test
    void jsonWithTheWrongStructureReturns400() throws Exception {
        MockHttpServletResponse response = postJson("/test/errors/registrations",
                "{\"email\": {\"nested\": true}, \"password\": \"long-enough\", \"fullName\": \"Name\"}");

        DocumentContext json = assertProblem(response, HttpStatus.BAD_REQUEST, ErrorCode.MALFORMED_REQUEST,
                "/test/errors/registrations");
        // The member is named, with the JSON type it needs; neither its value nor any Java type appears.
        assertThat(json.read("$.detail", String.class)).isEqualTo("Field 'email' must be a string.");
        assertThat(body(response)).doesNotContain("nested", "java.", "ProbeController", "String");
    }

    // ---- Members the request doesn't have ----

    @Test
    void anUnknownMemberReturns400NamingItButNotItsValue() throws Exception {
        MockHttpServletResponse response = postJson("/test/errors/registrations",
                "{\"email\": \"student@example.com\", \"password\": \"long-enough\", \"fullName\": \"Name\", "
                        + "\"nickname\": \"Canary-Value\"}");

        DocumentContext json = assertProblem(response, HttpStatus.BAD_REQUEST, ErrorCode.MALFORMED_REQUEST,
                "/test/errors/registrations");
        assertThat(json.read("$.detail", String.class)).isEqualTo("Field 'nickname' isn't recognized.");
        // Neither its value, nor the members the request does have, nor any Java name.
        assertThat(body(response)).doesNotContain("Canary-Value", "known properties", "Registration", "java.", "ignorable");
    }

    @Test
    void anUnknownMemberOfANestedObjectIsNamedWithItsPath() throws Exception {
        MockHttpServletResponse response = postJson("/test/errors/bookings",
                "{\"slot\": {\"start\": \"08:00\", \"end\": \"09:00\", \"room\": 7}}");

        DocumentContext json = assertProblem(response, HttpStatus.BAD_REQUEST, ErrorCode.MALFORMED_REQUEST,
                "/test/errors/bookings");
        assertThat(json.read("$.detail", String.class)).isEqualTo("Field 'slot.room' isn't recognized.");
    }

    @Test
    void anUnknownMemberInAnArrayIsNamedWithItsIndex() throws Exception {
        MockHttpServletResponse response = postJson("/test/errors/bookings",
                "{\"slot\": {\"start\": \"08:00\", \"end\": \"09:00\"}, \"guests\": [{\"name\": \"Ann\"}, {\"name\": \"Bo\", \"age\": 30}]}");

        DocumentContext json = assertProblem(response, HttpStatus.BAD_REQUEST, ErrorCode.MALFORMED_REQUEST,
                "/test/errors/bookings");
        assertThat(json.read("$.detail", String.class)).isEqualTo("Field 'guests[1].age' isn't recognized.");
    }

    /**
     * The member's name is the client's own. Only ordinary member names are quoted back: never an
     * overlong one, or one with spaces, markup, control characters, quotes, dots or letters outside
     * ASCII.
     */
    @ParameterizedTest
    @ValueSource(strings = {"<script>alert(1)</script>", "two words", "line\\nbreak", "tab\\there", "quote\\\"d", "a.b",
            "$where", "über", "0starts-with-a-digit", ""})
    void anUnknownMemberWithAnUnusualNameIsReportedWithoutQuotingIt(String name) throws Exception {
        MockHttpServletResponse response = postJson("/test/errors/registrations",
                "{\"email\": \"student@example.com\", \"password\": \"long-enough\", \"fullName\": \"Name\", \""
                        + name + "\": 1}");

        DocumentContext json = assertProblem(response, HttpStatus.BAD_REQUEST, ErrorCode.MALFORMED_REQUEST,
                "/test/errors/registrations");
        assertThat(json.read("$.detail", String.class)).isEqualTo("The request body has a field that isn't recognized.");
    }

    @Test
    void anOverlongMemberNameIsNotQuotedEither() throws Exception {
        String name = "a".repeat(65);
        MockHttpServletResponse response = postJson("/test/errors/registrations",
                "{\"email\": \"student@example.com\", \"password\": \"long-enough\", \"fullName\": \"Name\", \""
                        + name + "\": 1}");

        DocumentContext json = assertProblem(response, HttpStatus.BAD_REQUEST, ErrorCode.MALFORMED_REQUEST,
                "/test/errors/registrations");
        assertThat(json.read("$.detail", String.class)).isEqualTo("The request body has a field that isn't recognized.");
        assertThat(body(response)).doesNotContain(name);
        // The longest name that's still quoted: 64 characters.
        MockHttpServletResponse quoted = postJson("/test/errors/registrations",
                "{\"email\": \"student@example.com\", \"password\": \"long-enough\", \"fullName\": \"Name\", \""
                        + name.substring(1) + "\": 1}");
        assertThat(JsonPath.parse(body(quoted)).read("$.detail", String.class))
                .isEqualTo("Field '" + name.substring(1) + "' isn't recognized.");
    }

    @Test
    void aParameterOfTheWrongTypeReturns400WithoutJavaDetails() throws Exception {
        MockHttpServletResponse response = get("/test/errors/pages?page=abc");

        DocumentContext json = assertProblem(response, HttpStatus.BAD_REQUEST, ErrorCode.INVALID_PARAMETER,
                "/test/errors/pages");
        assertThat(json.read("$.detail", String.class)).isEqualTo("Parameter 'page' must be an integer.");
        assertThat(body(response)).doesNotContain("NumberFormatException", "java.lang", "abc");
    }

    @Test
    void aListParameterWithAnInvalidValueNamesTheValuesItAccepts() throws Exception {
        MockHttpServletResponse response = get("/test/errors/amenities?amenity=WHITEBOARD&amenity=SAUNA");

        DocumentContext json = assertProblem(response, HttpStatus.BAD_REQUEST, ErrorCode.INVALID_PARAMETER,
                "/test/errors/amenities");
        assertThat(json.read("$.detail", String.class))
                .isEqualTo("Parameter 'amenity' must be one of WHITEBOARD, PROJECTOR, DISPLAY_SCREEN, MONITOR.");
        assertThat(body(response)).doesNotContain("SAUNA", "List", "java.");
    }

    @Test
    void anArrayParameterWithAnInvalidValueNamesTheElementType() throws Exception {
        MockHttpServletResponse response = get("/test/errors/ids?id=1&id=x");

        DocumentContext json = assertProblem(response, HttpStatus.BAD_REQUEST, ErrorCode.INVALID_PARAMETER,
                "/test/errors/ids");
        assertThat(json.read("$.detail", String.class)).isEqualTo("Parameter 'id' must be an integer.");
    }

    @Test
    void aMissingParameterReturns400() throws Exception {
        MockHttpServletResponse response = get("/test/errors/pages");

        DocumentContext json = assertProblem(response, HttpStatus.BAD_REQUEST, ErrorCode.INVALID_PARAMETER,
                "/test/errors/pages");
        assertThat(json.read("$.detail", String.class)).contains("'page'");
    }

    // ---- Application exceptions ----

    @Test
    void resourceNotFoundReturns404() throws Exception {
        DocumentContext json = assertProblem(get("/test/errors/rooms/42"), HttpStatus.NOT_FOUND,
                ErrorCode.RESOURCE_NOT_FOUND, "/test/errors/rooms/42");

        assertThat(json.read("$.detail", String.class)).isEqualTo("Room 42 was not found.");
    }

    @Test
    void aConflictReturns409WithItsSpecificCode() throws Exception {
        DocumentContext json = assertProblem(get("/test/errors/conflict"), HttpStatus.CONFLICT,
                ErrorCode.DUPLICATE_ROOM_CODE, "/test/errors/conflict");

        assertThat(json.read("$.detail", String.class)).isEqualTo("A room with this code already exists.");
    }

    @Test
    void aBusinessRuleViolationReturns400() throws Exception {
        DocumentContext json = assertProblem(get("/test/errors/business-rule"), HttpStatus.BAD_REQUEST,
                ErrorCode.BUSINESS_RULE_VIOLATION, "/test/errors/business-rule");

        assertThat(json.read("$.detail", String.class)).isEqualTo("A room can't close before it opens.");
    }

    // ---- Persistence ----

    @Test
    void anOptimisticLockingFailureReturns409WithoutEntityDetails() throws Exception {
        MockHttpServletResponse response = get("/test/errors/stale-update");

        DocumentContext json = assertProblem(response, HttpStatus.CONFLICT, ErrorCode.OPTIMISTIC_LOCK_CONFLICT,
                "/test/errors/stale-update");
        assertThat(json.read("$.detail", String.class)).contains("changed by someone else");
        assertThat(body(response)).doesNotContain("com.studyroom", "optimistic locking failed");
    }

    @Test
    void aDatabaseUniqueViolationReturns409WithoutDatabaseDetails() throws Exception {
        MockHttpServletResponse response = get("/test/errors/duplicate-email");

        DocumentContext json = assertProblem(response, HttpStatus.CONFLICT, ErrorCode.DUPLICATE_EMAIL,
                "/test/errors/duplicate-email");
        assertThat(json.read("$.detail", String.class)).isEqualTo("An account with this email address already exists.");
        assertThat(body(response))
                .doesNotContain("duplicate key", "app_user_email_unique", "insert into", "alice@example.com");
    }

    @Test
    void aDeadlockNothingRetriedReturns503AndAsksTheClientToTryAgain() throws Exception {
        MockHttpServletResponse response = get("/test/errors/lock-victim");

        DocumentContext json = assertProblem(response, HttpStatus.SERVICE_UNAVAILABLE, ErrorCode.TEMPORARILY_UNAVAILABLE,
                "/test/errors/lock-victim");
        assertThat(json.read("$.detail", String.class))
                .isEqualTo("The database was busy with conflicting requests, and nothing was changed. Try again in a moment.");
        assertThat(response.getHeader(HttpHeaders.RETRY_AFTER)).isEqualTo("1");
        assertThat(body(response)).doesNotContain("deadlock", "40P01", "insert into", "Process");
    }

    @Test
    void exhaustedRetriesReturn503WithTheirRetryAfter() throws Exception {
        MockHttpServletResponse response = get("/test/errors/retries-exhausted");

        DocumentContext json = assertProblem(response, HttpStatus.SERVICE_UNAVAILABLE, ErrorCode.TEMPORARILY_UNAVAILABLE,
                "/test/errors/retries-exhausted");
        assertThat(json.read("$.detail", String.class)).isEqualTo("Nothing was saved. Try again.");
        // 1.5 seconds, rounded up to whole seconds.
        assertThat(response.getHeader(HttpHeaders.RETRY_AFTER)).isEqualTo("2");
        assertThat(body(response)).doesNotContain("40P01", "deadlock");
    }

    // ---- No database connection ----

    @Test
    void aRequestThatGotNoConnectionFromTheExhaustedPoolReturns503AndAsksTheClientToComeBack() throws Exception {
        MockHttpServletResponse response = get("/test/errors/pool-exhausted");

        DocumentContext json = assertProblem(response, HttpStatus.SERVICE_UNAVAILABLE, ErrorCode.SERVER_BUSY,
                "/test/errors/pool-exhausted");
        assertThat(json.read("$.detail", String.class)).isEqualTo(GlobalExceptionHandler.SERVER_BUSY_DETAIL);
        assertThat(response.getHeader(HttpHeaders.RETRY_AFTER)).isEqualTo("2");
        assertThat(body(response)).as("nothing of the pool, the driver or the persistence layer")
                .doesNotContain("studyroom-db", "Connection is not available", "total=", "JDBC", "Hikari", "EntityManager");
    }

    @Test
    void aDatabaseThatRefusesConnectionsIsStillAServerErrorAndNeverABusyServer() throws Exception {
        MockHttpServletResponse response = get("/test/errors/database-unreachable");

        DocumentContext json = assertProblem(response, HttpStatus.INTERNAL_SERVER_ERROR, ErrorCode.INTERNAL_SERVER_ERROR,
                "/test/errors/database-unreachable");
        assertThat(json.read("$.detail", String.class)).isEqualTo(GlobalExceptionHandler.UNEXPECTED_DETAIL);
        assertThat(response.getHeader(HttpHeaders.RETRY_AFTER)).isNull();
        assertThat(body(response)).doesNotContain("localhost", "5432", "refused", "08001", "Hikari", "studyroom-db");
    }

    // ---- Unexpected errors ----

    @Test
    void anUnexpectedErrorReturns500WithoutInternals() throws Exception {
        MockHttpServletResponse response = get("/test/errors/unexpected");

        DocumentContext json = assertProblem(response, HttpStatus.INTERNAL_SERVER_ERROR,
                ErrorCode.INTERNAL_SERVER_ERROR, "/test/errors/unexpected");
        assertThat(json.read("$.detail", String.class)).isEqualTo("An unexpected error occurred.");
        assertThat(body(response))
                .doesNotContain("hunter2", "10.0.0.5", "IllegalStateException", "at com.", "trace", "exception");
    }

    @Test
    void fatalJvmErrorsAreNotTurnedIntoResponses() {
        // Spring MVC wraps an Error thrown by a controller in a ServletException, which the
        // catch-all handler would match. It must decline it, so the Error reaches the container.
        assertThatThrownBy(() -> get("/test/errors/fatal"))
                .isInstanceOf(ServletException.class)
                .hasRootCauseInstanceOf(StackOverflowError.class);
    }

    @Test
    void accessDeniedExceptionsAreLeftToSpringSecurity() {
        // Thrown by @PreAuthorize, for example. Declined, it reaches Spring Security's exception
        // translation (not part of this slice), which answers 401 or 403 instead of a 500.
        assertThatThrownBy(() -> get("/test/errors/access-denied"))
                .isInstanceOf(ServletException.class)
                .hasRootCauseInstanceOf(AccessDeniedException.class);
    }

    @Test
    void authenticationExceptionsAreLeftToSpringSecurity() {
        assertThatThrownBy(() -> get("/test/errors/authentication-required"))
                .isInstanceOf(ServletException.class)
                .hasRootCauseInstanceOf(AuthenticationCredentialsNotFoundException.class);
    }

    // ---- Spring MVC's own errors use the same format ----

    @Test
    void anUnknownPathReturns404() throws Exception {
        MockHttpServletResponse response = get("/test/errors/no-such-endpoint");

        DocumentContext json = assertProblem(response, HttpStatus.NOT_FOUND, ErrorCode.RESOURCE_NOT_FOUND,
                "/test/errors/no-such-endpoint");
        assertThat(json.read("$.detail", String.class)).isEqualTo("No resource exists at this path.");
    }

    @Test
    void anUnsupportedMethodReturns405WithTheAllowedMethods() throws Exception {
        MockHttpServletResponse response = mockMvc.perform(MockMvcRequestBuilders.delete("/test/errors/registrations"))
                .andReturn().getResponse();

        assertProblem(response, HttpStatus.METHOD_NOT_ALLOWED, ErrorCode.METHOD_NOT_ALLOWED, "/test/errors/registrations");
        assertThat(response.getHeader(HttpHeaders.ALLOW)).contains("POST");
    }

    @Test
    void anUnsupportedContentTypeReturns415() throws Exception {
        MockHttpServletResponse response = mockMvc.perform(MockMvcRequestBuilders.post("/test/errors/registrations")
                        .contentType(MediaType.TEXT_PLAIN)
                        .content("email=student@example.com"))
                .andReturn().getResponse();

        assertProblem(response, HttpStatus.UNSUPPORTED_MEDIA_TYPE, ErrorCode.UNSUPPORTED_MEDIA_TYPE,
                "/test/errors/registrations");
    }

    @Test
    void problemsAreServedAsProblemJsonEvenWhenTheClientAsksForPlainJson() throws Exception {
        MockHttpServletResponse response = mockMvc.perform(MockMvcRequestBuilders.get("/test/errors/rooms/7")
                        .accept(MediaType.APPLICATION_JSON))
                .andReturn().getResponse();

        assertProblem(response, HttpStatus.NOT_FOUND, ErrorCode.RESOURCE_NOT_FOUND, "/test/errors/rooms/7");
    }

    // ---- Helpers ----

    /**
     * Asserts an RFC 9457 problem with this API's members and returns its JSON for further checks:
     * application/problem+json, type, title, status, detail, instance, code and the clock's timestamp.
     */
    private static DocumentContext assertProblem(MockHttpServletResponse response, HttpStatus status,
            ErrorCode code, String instance) throws Exception {
        assertThat(response.getStatus()).isEqualTo(status.value());
        assertThat(MediaType.parseMediaType(response.getContentType()).equalsTypeAndSubtype(MediaType.APPLICATION_PROBLEM_JSON))
                .as("content type %s", response.getContentType())
                .isTrue();

        DocumentContext json = JsonPath.parse(body(response));
        assertThat(json.read("$.type", String.class)).isEqualTo("about:blank");
        assertThat(json.read("$.title", String.class)).isEqualTo(status.getReasonPhrase());
        assertThat(json.read("$.status", Integer.class)).isEqualTo(status.value());
        assertThat(json.read("$.detail", String.class)).isNotBlank();
        assertThat(json.read("$.instance", String.class)).isEqualTo(instance);
        assertThat(json.read("$.code", String.class)).isEqualTo(code.name());
        assertThat(json.read("$.timestamp", String.class)).isEqualTo(EXPECTED_TIMESTAMP);
        return json;
    }

    private MockHttpServletResponse get(String uri) throws Exception {
        return mockMvc.perform(MockMvcRequestBuilders.get(uri)).andReturn().getResponse();
    }

    private MockHttpServletResponse postJson(String uri, String json) throws Exception {
        MockHttpServletRequestBuilder request = MockMvcRequestBuilders.post(uri)
                .contentType(MediaType.APPLICATION_JSON)
                .content(json);
        return mockMvc.perform(request).andReturn().getResponse();
    }

    private static String body(MockHttpServletResponse response) throws Exception {
        return response.getContentAsString(StandardCharsets.UTF_8);
    }

    /** Test-only endpoints that fail in every way the handler must cover. */
    @RestController
    @RequestMapping("/test/errors")
    static class ProbeController {

        record Registration(
                @NotBlank @Email String email,
                @NotBlank @Size(min = 8, max = 72) String password,
                @NotBlank String fullName) {
        }

        @PostMapping("/registrations")
        ResponseEntity<Void> register(@Valid @RequestBody Registration registration) {
            return ResponseEntity.noContent().build();
        }

        record Booking(Slot slot, List<Guest> guests) {
        }

        record Slot(String start, String end) {
        }

        record Guest(String name) {
        }

        @PostMapping("/bookings")
        ResponseEntity<Void> book(@RequestBody Booking booking) {
            return ResponseEntity.noContent().build();
        }

        @GetMapping("/pages")
        String page(@RequestParam int page) {
            return "page " + page;
        }

        @GetMapping("/sizes")
        String size(@RequestParam @Min(1) @Max(100) int size) {
            return "size " + size;
        }

        @GetMapping("/amenities")
        String amenities(@RequestParam List<Amenity> amenity) {
            return "amenities " + amenity;
        }

        @GetMapping("/ids")
        String ids(@RequestParam long[] id) {
            return "ids " + id.length;
        }

        @GetMapping("/rooms/{id}")
        String room(@PathVariable long id) {
            throw ResourceNotFoundException.of("Room", id);
        }

        @GetMapping("/conflict")
        void conflict() {
            throw new ResourceConflictException(ErrorCode.DUPLICATE_ROOM_CODE, "A room with this code already exists.");
        }

        @GetMapping("/business-rule")
        void businessRule() {
            throw new BusinessRuleViolationException("A room can't close before it opens.");
        }

        @GetMapping("/stale-update")
        void staleUpdate() {
            throw new ObjectOptimisticLockingFailureException(Room.class, 7L);
        }

        @GetMapping("/duplicate-email")
        void duplicateEmail() {
            PSQLException driverError = new PSQLException(new ServerErrorMessage(
                    "SERROR\0C23505\0Mduplicate key value violates unique constraint \"app_user_email_unique\"\0"
                            + "DKey (email)=(alice@example.com) already exists.\0napp_user_email_unique\0"));
            throw new DataIntegrityViolationException(
                    "could not execute statement [insert into app_user (email) values (?)]", driverError);
        }

        @GetMapping("/lock-victim")
        void lockVictim() {
            PSQLException driverError = new PSQLException(new ServerErrorMessage(
                    "SERROR\0C40P01\0Mdeadlock detected\0DProcess 4242 waits for ShareLock on transaction 777.\0"));
            throw new CannotAcquireLockException("could not execute statement [insert into reservation (...)]", driverError);
        }

        @GetMapping("/retries-exhausted")
        void retriesExhausted() {
            throw new TemporarilyUnavailableException("Nothing was saved. Try again.", Duration.ofMillis(1500),
                    new CannotAcquireLockException("deadlock detected (40P01)"));
        }

        /** HikariCP's timeout as Spring and Hibernate wrap it when a transaction can't get its connection. */
        @GetMapping("/pool-exhausted")
        void poolExhausted() {
            String timeout = "studyroom-db - Connection is not available, request timed out after 5000ms "
                    + "(total=10, active=10, idle=0, waiting=3)";
            throw new CannotCreateTransactionException("Could not open JPA EntityManager for transaction",
                    new JDBCConnectionException("Unable to acquire JDBC Connection [" + timeout + "]",
                            new SQLTransientConnectionException(timeout)));
        }

        /** The same timeout from a pool whose database refused the connections it tried to open. */
        @GetMapping("/database-unreachable")
        void databaseUnreachable() {
            PSQLException refused = new PSQLException("Connection to localhost:5432 refused.",
                    PSQLState.CONNECTION_UNABLE_TO_CONNECT);
            SQLTransientConnectionException timeout = new SQLTransientConnectionException(
                    "studyroom-db - Connection is not available, request timed out after 5000ms "
                            + "(total=0, active=0, idle=0, waiting=1)", "08001", refused);
            timeout.setNextException(refused);
            throw new CannotCreateTransactionException("Could not open JPA EntityManager for transaction",
                    new JDBCConnectionException("Unable to acquire JDBC Connection", timeout));
        }

        @GetMapping("/unexpected")
        void unexpected() {
            throw new IllegalStateException("Connection to 10.0.0.5 failed: password=hunter2");
        }

        @GetMapping("/fatal")
        void fatal() {
            throw new StackOverflowError("simulated");
        }

        @GetMapping("/access-denied")
        void accessDenied() {
            throw new AccessDeniedException("simulated");
        }

        @GetMapping("/authentication-required")
        void authenticationRequired() {
            throw new AuthenticationCredentialsNotFoundException("simulated");
        }
    }
}

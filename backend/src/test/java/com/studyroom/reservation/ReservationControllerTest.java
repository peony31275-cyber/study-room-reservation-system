package com.studyroom.reservation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.jayway.jsonpath.DocumentContext;
import com.jayway.jsonpath.JsonPath;
import com.studyroom.security.CurrentUser;
import com.studyroom.security.JwtConfig;
import com.studyroom.security.SecurityConfig;
import com.studyroom.security.TokenService;
import com.studyroom.support.TestClockConfiguration;
import com.studyroom.user.AccountStatus;
import com.studyroom.user.Role;
import com.studyroom.user.UserService;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;

/**
 * The reservation endpoints' HTTP contract in a web slice, with the application's real security
 * configuration and mocked services: who gets through, how bodies and parameters are bound and
 * refused (always before a service is called), and that the caller always comes from the token.
 * The booking integration tests cover the same endpoints against PostgreSQL.
 */
@WebMvcTest(controllers = {ReservationController.class, AdminReservationController.class})
@Import({SecurityConfig.class, JwtConfig.class, TokenService.class, TestClockConfiguration.class})
class ReservationControllerTest {

    private static final long STUDENT_ID = 42;
    private static final long ADMIN_ID = 7;
    private static final String BODY = """
            {"seatId": 12, "startTime": "2026-11-20T10:00:00-08:00", "endTime": "2026-11-20T12:00:00-08:00"}""";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private TokenService tokens;

    @MockitoBean
    private BookingService bookings;

    @MockitoBean
    private ReservationService reservations;

    @MockitoBean
    private ReservationAdministrationService administration;

    /** The account lookup behind every token. */
    @MockitoBean
    private UserService users;

    private String studentToken;
    private String adminToken;

    @BeforeEach
    void signIn() {
        when(users.findAccountStatus(STUDENT_ID)).thenReturn(Optional.of(new AccountStatus(STUDENT_ID, Role.STUDENT, true)));
        when(users.findAccountStatus(ADMIN_ID)).thenReturn(Optional.of(new AccountStatus(ADMIN_ID, Role.ADMIN, true)));
        studentToken = tokens.issue(STUDENT_ID, Role.STUDENT).value();
        adminToken = tokens.issue(ADMIN_ID, Role.ADMIN).value();
        when(bookings.book(any(), any())).thenReturn(response(77));
        when(reservations.listOwn(any(), any(), anyInt(), anyInt(), any())).thenAnswer(call ->
                new PageImpl<ReservationResponse>(List.of(), PageRequest.of(call.getArgument(2), call.getArgument(3)), 0));
        when(administration.search(any(), anyInt(), anyInt(), any())).thenAnswer(call ->
                new PageImpl<AdminReservationResponse>(List.of(), PageRequest.of(call.getArgument(1), call.getArgument(2)), 0));
    }

    // ---- Who gets through ----

    @ParameterizedTest(name = "{0} {1}")
    @CsvSource({"POST, /api/v1/reservations", "GET, /api/v1/reservations/my", "GET, /api/v1/reservations/1",
            "DELETE, /api/v1/reservations/1", "POST, /api/v1/reservations/1/check-in", "GET, /api/v1/admin/reservations",
            "DELETE, /api/v1/admin/reservations/1"})
    void anonymousRequestsAreAskedToAuthenticate(String method, String path) throws Exception {
        MockHttpServletResponse response = perform(request(method, path).contentType(MediaType.APPLICATION_JSON).content(BODY));

        assertThat(response.getStatus()).isEqualTo(401);
        assertThat(code(response)).isEqualTo("AUTHENTICATION_REQUIRED");
        verifyNoInteractions(bookings, reservations, administration);
    }

    @ParameterizedTest(name = "{0} {1}")
    @CsvSource({"GET, /api/v1/admin/reservations", "DELETE, /api/v1/admin/reservations/1"})
    void studentsAreDeniedTheAdministration(String method, String path) throws Exception {
        MockHttpServletResponse response = perform(request(method, path).header(HttpHeaders.AUTHORIZATION, "Bearer " + studentToken));

        assertThat(response.getStatus()).isEqualTo(403);
        assertThat(code(response)).isEqualTo("ACCESS_DENIED");
        verifyNoInteractions(administration);
    }

    // ---- Booking ----

    @Test
    void aBookingIsBoundFromTheBodyAndBelongsToTheTokensAccount() throws Exception {
        MockHttpServletResponse response = perform(post("/api/v1/reservations", studentToken).content(BODY));

        assertThat(response.getStatus()).isEqualTo(201);
        assertThat(response.getHeader(HttpHeaders.LOCATION)).isEqualTo("http://localhost/api/v1/reservations/77");
        assertThat(JsonPath.parse(body(response)).read("$.id", Long.class)).isEqualTo(77L);
        verify(bookings).book(new CreateReservationRequest(12L, OffsetDateTime.parse("2026-11-20T10:00:00-08:00"),
                OffsetDateTime.parse("2026-11-20T12:00:00-08:00")), new CurrentUser(STUDENT_ID, Role.STUDENT));
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"userId", "status", "user", "createdAt"})
    void aBodyNamingAnythingButTheSeatAndTheTimesIsRefused(String member) throws Exception {
        String body = BODY.replace("{", "{\"" + member + "\": 1, ");

        MockHttpServletResponse response = perform(post("/api/v1/reservations", studentToken).content(body));

        assertThat(response.getStatus()).isEqualTo(400);
        assertThat(code(response)).isEqualTo("MALFORMED_REQUEST");
        assertThat(JsonPath.parse(body(response)).read("$.detail", String.class)).isEqualTo("Field '" + member + "' isn't recognized.");
        verifyNoInteractions(bookings);
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"\"2026-11-20T10:00:00\"", "\"2026-11-20\"", "1763661600", "\"\"", "true", "{\"at\": 1}"})
    void aStartTimeMustBeATimestampWithAnOffset(String startTime) throws Exception {
        String body = BODY.replace("\"2026-11-20T10:00:00-08:00\"", startTime);

        MockHttpServletResponse response = perform(post("/api/v1/reservations", studentToken).content(body));

        assertThat(response.getStatus()).isEqualTo(400);
        assertThat(code(response)).isEqualTo("MALFORMED_REQUEST");
        assertThat(JsonPath.parse(body(response)).read("$.detail", String.class))
                .isEqualTo("Field 'startTime' must be an ISO-8601 timestamp.");
        verifyNoInteractions(bookings);
    }

    @Test
    void aBookingWithoutItsMembersReportsEachOne() throws Exception {
        MockHttpServletResponse response = perform(post("/api/v1/reservations", studentToken).content("{\"seatId\": null}"));

        DocumentContext problem = JsonPath.parse(body(response));
        assertThat(response.getStatus()).isEqualTo(400);
        assertThat(problem.read("$.fieldErrors[*].field", List.class)).containsExactly("endTime", "seatId", "startTime");
        verifyNoInteractions(bookings);
    }

    // ---- The caller's reservations ----

    @Test
    void theCallersListBindsItsFiltersAndAlwaysNamesTheCaller() throws Exception {
        perform(get("/api/v1/reservations/my", studentToken).param("status", "CONFIRMED", "CHECKED_IN")
                .param("from", "2026-11-20T00:00:00Z").param("to", "2026-11-21T00:00:00+01:00")
                .param("page", "2").param("size", "5").param("sort", "createdAt,asc"));

        verify(reservations).listOwn(new CurrentUser(STUDENT_ID, Role.STUDENT),
                new ReservationSearchCriteria(null, null, null, Set.of(ReservationStatus.CONFIRMED, ReservationStatus.CHECKED_IN),
                        Instant.parse("2026-11-20T00:00:00Z"), Instant.parse("2026-11-20T23:00:00Z")),
                2, 5, new ReservationSort(ReservationSort.Field.CREATED_AT, Sort.Direction.ASC));
    }

    @Test
    void theCallersListDefaultsToTheFirstTenNewestFirst() throws Exception {
        MockHttpServletResponse response = perform(get("/api/v1/reservations/my", studentToken));

        assertThat(response.getStatus()).isEqualTo(200);
        verify(reservations).listOwn(eq(new CurrentUser(STUDENT_ID, Role.STUDENT)),
                eq(ReservationSearchCriteria.of(null, null, null, null, null, null)), eq(0), eq(10),
                eq(ReservationSort.parse("startTime,desc")));
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '|', value = {"size=0|VALIDATION_FAILED", "size=51|VALIDATION_FAILED", "page=10001|VALIDATION_FAILED",
            "sort=id|VALIDATION_FAILED", "status=BOOKED|INVALID_PARAMETER", "from=2026-11-20T00:00:00|INVALID_PARAMETER",
            "from=yesterday|INVALID_PARAMETER", "from=2026-11-21T00:00:00Z&to=2026-11-20T00:00:00Z|INVALID_TIME_RANGE"})
    void invalidListParametersAreRefusedBeforeTheService(String query, String code) throws Exception {
        MockHttpServletResponse response = perform(get("/api/v1/reservations/my?" + query, studentToken));

        assertThat(response.getStatus()).isEqualTo(400);
        assertThat(code(response)).isEqualTo(code);
        verifyNoInteractions(reservations);
    }

    @Test
    void readingAndCancellingPassTheIdAndTheCaller() throws Exception {
        when(reservations.getOwn(anyLong(), any())).thenReturn(response(5));
        when(reservations.cancelOwn(anyLong(), any())).thenReturn(response(5));

        assertThat(perform(get("/api/v1/reservations/5", studentToken)).getStatus()).isEqualTo(200);
        assertThat(perform(request("DELETE", "/api/v1/reservations/5").header(HttpHeaders.AUTHORIZATION, "Bearer " + studentToken))
                .getStatus()).isEqualTo(200);

        verify(reservations).getOwn(5, new CurrentUser(STUDENT_ID, Role.STUDENT));
        verify(reservations).cancelOwn(5, new CurrentUser(STUDENT_ID, Role.STUDENT));
    }

    @Test
    void anIdThatIsNotANumberIsAnInvalidParameter() throws Exception {
        MockHttpServletResponse response = perform(get("/api/v1/reservations/latest", studentToken));

        assertThat(response.getStatus()).isEqualTo(400);
        assertThat(code(response)).isEqualTo("INVALID_PARAMETER");
        verifyNoInteractions(reservations);
    }

    // ---- Check-in ----

    @Test
    void aCheckInPassesTheIdAndTheCallerAndAnswersWithTheReservationAndItsVersion() throws Exception {
        ReservationResponse checkedIn = new ReservationResponse(5, ReservationStatus.CHECKED_IN, Instant.parse("2026-11-20T18:00:00Z"),
                Instant.parse("2026-11-20T20:00:00Z"), new ReservedRoom(1, "Q01", "Quiet Room", 2), new ReservedSeat(12, "A12"),
                Instant.parse("2026-11-10T15:30:00Z"), Instant.parse("2026-11-20T17:50:00Z"), null, null, null, 1);
        when(reservations.checkInOwn(anyLong(), any())).thenReturn(checkedIn);

        MockHttpServletResponse response = perform(MockMvcRequestBuilders.post("/api/v1/reservations/5/check-in")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + studentToken));

        assertThat(response.getStatus()).isEqualTo(200);
        DocumentContext json = JsonPath.parse(body(response));
        assertThat(json.read("$.status", String.class)).isEqualTo("CHECKED_IN");
        assertThat(json.read("$.version", Long.class)).isEqualTo(1L);
        assertThat(json.read("$.checkedInAt", String.class)).isEqualTo("2026-11-20T17:50:00Z");
        verify(reservations).checkInOwn(5, new CurrentUser(STUDENT_ID, Role.STUDENT));
    }

    @Test
    void aCheckInNeedsNoBodyAndIgnoresOneNamingAnotherUser() throws Exception {
        when(reservations.checkInOwn(anyLong(), any())).thenReturn(response(5));

        MockHttpServletResponse response = perform(post("/api/v1/reservations/5/check-in", studentToken)
                .content("{\"userId\": 99}"));

        // The body isn't read at all: whose reservation it is comes from the token, as always.
        assertThat(response.getStatus()).isEqualTo(200);
        verify(reservations).checkInOwn(5, new CurrentUser(STUDENT_ID, Role.STUDENT));
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"/api/v1/reservations/latest/check-in", "/api/v1/reservations/1.5/check-in"})
    void aCheckInWithAnIdThatIsNotANumberIsRefusedBeforeTheService(String path) throws Exception {
        MockHttpServletResponse response = perform(MockMvcRequestBuilders.post(path)
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + studentToken));

        assertThat(response.getStatus()).isEqualTo(400);
        assertThat(code(response)).isEqualTo("INVALID_PARAMETER");
        verifyNoInteractions(reservations);
    }

    @Test
    void aCheckInIsAPostOnly() throws Exception {
        MockHttpServletResponse response = perform(get("/api/v1/reservations/5/check-in", studentToken));

        assertThat(response.getStatus()).isEqualTo(405);
        assertThat(code(response)).isEqualTo("METHOD_NOT_ALLOWED");
        verifyNoInteractions(reservations);
    }

    // ---- Administrators ----

    @Test
    void theAdministratorsSearchBindsEveryFilter() throws Exception {
        perform(get("/api/v1/admin/reservations?userId=3&roomId=4&seatId=5&status=CANCELLED&from=2026-11-20T00:00:00Z"
                + "&size=50", adminToken));

        verify(administration).search(new ReservationSearchCriteria(3L, 4L, 5L, Set.of(ReservationStatus.CANCELLED),
                Instant.parse("2026-11-20T00:00:00Z"), null), 0, 50, ReservationSort.parse("startTime,desc"));
    }

    @Test
    void anAdministratorsCancellationPassesTheReason() throws Exception {
        when(administration.cancel(anyLong(), any(), any())).thenReturn(null);

        perform(request("DELETE", "/api/v1/admin/reservations/9").param("reason", "Closed for cleaning")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken));

        verify(administration).cancel(9, "Closed for cleaning", new CurrentUser(ADMIN_ID, Role.ADMIN));
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"line\nbreak", "tab\there", "carriage\rreturn"})
    void aReasonWithControlCharactersIsRefused(String reason) throws Exception {
        MockHttpServletResponse response = perform(request("DELETE", "/api/v1/admin/reservations/9").param("reason", reason)
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken));

        assertThat(response.getStatus()).isEqualTo(400);
        assertThat(code(response)).isEqualTo("VALIDATION_FAILED");
        verifyNoInteractions(administration);
    }

    @Test
    void aReasonLongerThanTheColumnIsRefused() throws Exception {
        MockHttpServletResponse response = perform(request("DELETE", "/api/v1/admin/reservations/9")
                .param("reason", "x".repeat(256)).header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken));

        assertThat(response.getStatus()).isEqualTo(400);
        assertThat(JsonPath.parse(body(response)).read("$.fieldErrors[0].message", String.class))
                .isEqualTo("must be at most 255 characters");
        verifyNoInteractions(administration);
    }

    // ---- Helpers ----

    private static ReservationResponse response(long id) {
        return new ReservationResponse(id, ReservationStatus.CONFIRMED, Instant.parse("2026-11-20T18:00:00Z"),
                Instant.parse("2026-11-20T20:00:00Z"), new ReservedRoom(1, "Q01", "Quiet Room", 2), new ReservedSeat(12, "A12"),
                Instant.parse("2026-11-10T15:30:00Z"), null, null, null, null, 0);
    }

    private MockHttpServletRequestBuilder post(String path, String token) {
        return MockMvcRequestBuilders.post(path).header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                .contentType(MediaType.APPLICATION_JSON);
    }

    private MockHttpServletRequestBuilder get(String path, String token) {
        return MockMvcRequestBuilders.get(path).header(HttpHeaders.AUTHORIZATION, "Bearer " + token);
    }

    private static MockHttpServletRequestBuilder request(String method, String path) {
        return MockMvcRequestBuilders.request(HttpMethod.valueOf(method), path);
    }

    private MockHttpServletResponse perform(MockHttpServletRequestBuilder request) throws Exception {
        return mockMvc.perform(request).andReturn().getResponse();
    }

    private static String body(MockHttpServletResponse response) throws Exception {
        return response.getContentAsString(StandardCharsets.UTF_8);
    }

    private static String code(MockHttpServletResponse response) throws Exception {
        return JsonPath.parse(body(response)).read("$.code", String.class);
    }
}

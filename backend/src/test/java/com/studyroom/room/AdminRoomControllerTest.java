package com.studyroom.room;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.jayway.jsonpath.DocumentContext;
import com.jayway.jsonpath.JsonPath;
import com.studyroom.common.error.ErrorCode;
import com.studyroom.common.error.ResourceConflictException;
import com.studyroom.common.error.ResourceNotFoundException;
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
import java.time.LocalTime;
import java.util.List;
import java.util.Map;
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
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;

/**
 * The administrators' endpoints' HTTP contract in a web slice, with the application's real security
 * configuration and a mocked service: who gets through, how bodies and parameters are bound and
 * rejected (always before the service is called), the errors clients see, and the JSON of the
 * responses. The {@code Admin*IT} tests cover the same endpoints against PostgreSQL.
 */
@WebMvcTest(controllers = {AdminRoomController.class, AdminSeatController.class})
@Import({SecurityConfig.class, JwtConfig.class, TokenService.class, TestClockConfiguration.class})
class AdminRoomControllerTest {

    private static final long ADMIN_ID = 7;
    private static final long STUDENT_ID = 42;
    private static final long DISABLED_ADMIN_ID = 9;
    private static final CurrentUser ADMIN = new CurrentUser(ADMIN_ID, Role.ADMIN);
    private static final String ROOMS = "/api/v1/admin/rooms";
    private static final Instant CREATED = Instant.parse("2026-11-10T15:30:00.123456Z");
    private static final Instant UPDATED = Instant.parse("2026-11-11T09:15:00Z");

    private static final String VALID_ROOM = """
            {"code": " l2-q05 ", "name": " West Reading Room ", "floor": 2, "roomType": "QUIET",
             "description": "Desks by the west windows.", "openingHours": {"opensAt": "08:00", "closesAt": "22:00"},
             "amenities": ["WHITEBOARD", "PROJECTOR"]}""";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private TokenService tokens;

    @MockitoBean
    private RoomAdministrationService rooms;

    /** The account lookup behind every token: an administrator, a student, a disabled administrator. */
    @MockitoBean
    private UserService users;

    private String adminToken;
    private String studentToken;

    @BeforeEach
    void signIn() {
        when(users.findAccountStatus(ADMIN_ID)).thenReturn(Optional.of(new AccountStatus(ADMIN_ID, Role.ADMIN, true)));
        when(users.findAccountStatus(STUDENT_ID)).thenReturn(Optional.of(new AccountStatus(STUDENT_ID, Role.STUDENT, true)));
        when(users.findAccountStatus(DISABLED_ADMIN_ID))
                .thenReturn(Optional.of(new AccountStatus(DISABLED_ADMIN_ID, Role.ADMIN, false)));
        adminToken = tokens.issue(ADMIN_ID, Role.ADMIN).value();
        studentToken = tokens.issue(STUDENT_ID, Role.STUDENT).value();
        when(rooms.search(any(), any(), anyInt(), anyInt(), any())).thenAnswer(call ->
                new PageImpl<AdminRoomSummaryResponse>(List.of(), PageRequest.of(call.getArgument(2), call.getArgument(3)), 0));
    }

    // ---- Who gets through ----

    @ParameterizedTest(name = "{0} {1}")
    @CsvSource({"GET, /api/v1/admin/rooms", "GET, /api/v1/admin/rooms/1", "POST, /api/v1/admin/rooms",
            "PATCH, /api/v1/admin/rooms/1", "PATCH, /api/v1/admin/rooms/1/status", "POST, /api/v1/admin/rooms/1/seats",
            "PATCH, /api/v1/admin/seats/1"})
    void anonymousRequestsAreAskedToAuthenticate(String method, String path) throws Exception {
        MockHttpServletResponse response = perform(request(method, path).contentType(MediaType.APPLICATION_JSON).content("{}"));

        assertProblem(response, 401, "AUTHENTICATION_REQUIRED");
        assertThat(response.getHeader(HttpHeaders.WWW_AUTHENTICATE)).isEqualTo("Bearer");
        verifyNoInteractions(rooms);
    }

    @ParameterizedTest(name = "{0} {1}")
    @CsvSource({"GET, /api/v1/admin/rooms", "GET, /api/v1/admin/rooms/1", "POST, /api/v1/admin/rooms",
            "PATCH, /api/v1/admin/rooms/1", "PATCH, /api/v1/admin/rooms/1/status", "POST, /api/v1/admin/rooms/1/seats",
            "PATCH, /api/v1/admin/seats/1"})
    void studentsAreDeniedEvenWithAValidBody(String method, String path) throws Exception {
        String body = path.endsWith("/seats") ? "{\"seats\": [{\"label\": \"A1\"}]}"
                : path.endsWith("/status") ? "{\"active\": false, \"version\": 0}"
                : method.equals("POST") ? VALID_ROOM : "{\"version\": 0}";

        MockHttpServletResponse response = perform(request(method, path).header(HttpHeaders.AUTHORIZATION, "Bearer " + studentToken)
                .contentType(MediaType.APPLICATION_JSON).content(body));

        assertProblem(response, 403, "ACCESS_DENIED");
        assertThat(response.getHeader(HttpHeaders.WWW_AUTHENTICATE)).isEqualTo("Bearer error=\"insufficient_scope\"");
        verifyNoInteractions(rooms);
    }

    @Test
    void aStudentLearnsNothingAboutValidationFromAnInvalidBody() throws Exception {
        MockHttpServletResponse response = perform(request("POST", ROOMS)
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + studentToken)
                .contentType(MediaType.APPLICATION_JSON).content("{\"code\": \"not valid!\"}"));

        assertProblem(response, 403, "ACCESS_DENIED");
        assertThat(body(response)).doesNotContain("fieldErrors", "code\":\"not");
    }

    @Test
    void aDisabledAdministratorsTokenNoLongerWorks() throws Exception {
        String token = tokens.issue(DISABLED_ADMIN_ID, Role.ADMIN).value();

        MockHttpServletResponse response = perform(request("GET", ROOMS).header(HttpHeaders.AUTHORIZATION, "Bearer " + token));

        assertProblem(response, 401, "INVALID_ACCESS_TOKEN");
        verifyNoInteractions(rooms);
    }

    // ---- Listing ----

    @Test
    void theListDefaultsToEveryRoomOfAnyStatusOnTheFirstPageOfTenByCode() throws Exception {
        MockHttpServletResponse response = perform(admin("GET", ROOMS));

        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(object(response))
                .isEqualTo(Map.of("content", List.of(), "page", 0, "size", 10, "totalElements", 0, "totalPages", 0));
        verify(rooms).search(RoomSearchCriteria.ANY, null, 0, 10, new RoomSort(RoomSort.Field.CODE, Sort.Direction.ASC));
    }

    @Test
    void theStatusFilterAndTheBrowsingFiltersReachTheService() throws Exception {
        MockHttpServletResponse response = perform(admin("GET", ROOMS).param("active", "false").param("floor", "2")
                .param("type", "GROUP").param("amenity", "WHITEBOARD").param("minSeats", "3").param("page", "1")
                .param("size", "50").param("sort", "name,desc"));

        assertThat(response.getStatus()).isEqualTo(200);
        verify(rooms).search(new RoomSearchCriteria(2, RoomType.GROUP, Set.of(Amenity.WHITEBOARD), 3), false, 1, 50,
                new RoomSort(RoomSort.Field.NAME, Sort.Direction.DESC));
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '|', value = {
            "active=maybe|INVALID_PARAMETER|Parameter 'active' must be true or false.",
            "size=51|VALIDATION_FAILED|Request validation failed.",
            "page=-1|VALIDATION_FAILED|Request validation failed.",
            "sort=price|VALIDATION_FAILED|Request validation failed.",
            "type=quiet|INVALID_PARAMETER|Parameter 'type' must be one of QUIET, GROUP, COMPUTER."})
    void invalidListParametersAreRejectedBeforeAnyQuery(String query, String code, String detail) throws Exception {
        MockHttpServletResponse response = perform(admin("GET", ROOMS + "?" + query));

        DocumentContext json = assertProblem(response, 400, code);
        assertThat(json.read("$.detail", String.class)).isEqualTo(detail);
        verifyNoInteractions(rooms);
    }

    // ---- Creating a room ----

    @Test
    void aCreatedRoomIsAnswered201WithItsLocation() throws Exception {
        when(rooms.createRoom(any(), any())).thenReturn(details(5, List.of()));

        MockHttpServletResponse response = perform(admin("POST", ROOMS).contentType(MediaType.APPLICATION_JSON).content(VALID_ROOM));

        assertThat(response.getStatus()).isEqualTo(201);
        assertThat(response.getHeader(HttpHeaders.LOCATION)).isEqualTo("http://localhost/api/v1/admin/rooms/5");
        assertThat(json(response).read("$.id", Integer.class)).isEqualTo(5);
        verify(rooms).createRoom(new CreateRoomRequest("L2-Q05", "West Reading Room", 2, RoomType.QUIET,
                "Desks by the west windows.", new OpeningHours(LocalTime.of(8, 0), LocalTime.of(22, 0)),
                Set.of(Amenity.WHITEBOARD, Amenity.PROJECTOR), null), ADMIN);
    }

    /**
     * Request bodies are read strictly. A member the request doesn't have, misspelled or simply not
     * part of it (an id, a version on creation, a computed count), is refused and named, never
     * dropped while the rest of the request goes through. Its value isn't echoed.
     */
    @ParameterizedTest(name = "{0} {1}: {3}")
    @CsvSource(delimiter = '|', value = {
            "POST |/api/v1/admin/rooms|{\"code\": \"G9\", \"nam\": \"Typo Room\", \"floor\": 1, \"roomType\": \"GROUP\"}|nam|Typo Room",
            "POST |/api/v1/admin/rooms|{\"code\": \"G9\", \"name\": \"Room\", \"floor\": 1, \"id\": 98765}|id|98765",
            "POST |/api/v1/admin/rooms|{\"code\": \"G9\", \"name\": \"Room\", \"version\": 86420}|version|86420",
            "POST |/api/v1/admin/rooms|{\"code\": \"G9\", \"name\": \"Room\", \"capacity\": 31337}|capacity|31337",
            "POST |/api/v1/admin/rooms|{\"openingHours\": {\"opensAt\": \"08:00\", \"closesAt\": \"22:00\", \"closes\": \"23:45\"}}|openingHours.closes|23:45",
            "PATCH|/api/v1/admin/rooms/5|{\"nam\": \"Renamed Room\", \"version\": 3}|nam|Renamed Room",
            "PATCH|/api/v1/admin/rooms/5|{\"name\": \"Renamed\", \"version\": 3, \"updatedAt\": \"2031-01-01T00:00:00Z\"}|updatedAt|2031-01-01",
            "PATCH|/api/v1/admin/rooms/5/status|{\"active\": false, \"version\": 3, \"reason\": \"Burst pipe\"}|reason|Burst pipe",
            "POST |/api/v1/admin/rooms/5/seats|{\"seats\": [{\"label\": \"A1\"}, {\"label\": \"A2\", \"hasPowerOutlets\": true}]}|seats[1].hasPowerOutlets|true",
            "POST |/api/v1/admin/rooms/5/seats|{\"seats\": [{\"label\": \"A1\"}], \"roomId\": 6543}|roomId|6543",
            "PATCH|/api/v1/admin/seats/31|{\"lable\": \"C3\", \"version\": 1}|lable|C3",
            "PATCH|/api/v1/admin/seats/31|{\"label\": \"C3\", \"version\": 1, \"room\": 6543}|room|6543"})
    void aMemberTheRequestDoesntHaveIsRejectedAndNamedBeforeTheServiceIsCalled(String method, String path, String body,
            String member, String value) throws Exception {
        MockHttpServletResponse response = perform(admin(method.strip(), path).contentType(MediaType.APPLICATION_JSON)
                .content(body));

        DocumentContext json = assertProblem(response, 400, "MALFORMED_REQUEST");
        assertThat(json.read("$.detail", String.class)).isEqualTo("Field '" + member + "' isn't recognized.");
        assertThat(body(response)).as("the value isn't echoed").doesNotContain(value);
        verifyNoInteractions(rooms);
    }

    @Test
    void anInvalidRoomIsRejectedWithEveryFieldErrorBeforeTheServiceIsCalled() throws Exception {
        String body = """
                {"code": "L2_Q05", "name": "  ", "floor": 300, "description": "Tab\\there",
                 "openingHours": {"opensAt": "22:00", "closesAt": "08:00"}}""";

        MockHttpServletResponse response = perform(admin("POST", ROOMS).contentType(MediaType.APPLICATION_JSON).content(body));

        DocumentContext json = assertProblem(response, 400, "VALIDATION_FAILED");
        assertThat(json.read("$.fieldErrors", List.class)).containsExactly(
                Map.of("field", "code", "message", RoomInputRules.CODE_FORMAT),
                Map.of("field", "description", "message", RoomInputRules.MULTI_LINE_MESSAGE),
                Map.of("field", "floor", "message", "must be between -10 and 200"),
                Map.of("field", "name", "message", "must be 1 to 100 characters long"),
                Map.of("field", "openingHours.closesAt", "message", OpeningHoursValidator.CLOSES_AFTER_OPENING),
                Map.of("field", "roomType", "message", "must not be null"));
        assertThat(body(response)).as("no rejected value is echoed").doesNotContain("L2_Q05", "Tab");
        verifyNoInteractions(rooms);
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '|', value = {
            "\"roomType\": \"LOUNGE\"|Field 'roomType' must be one of QUIET, GROUP, COMPUTER.",
            "\"roomType\": \"quiet\"|Field 'roomType' must be one of QUIET, GROUP, COMPUTER.",
            "\"floor\": \"two\"|Field 'floor' must be an integer.",
            "\"floor\": 1.5|Field 'floor' must be an integer.",
            "\"floor\": true|Field 'floor' must be an integer.",
            "\"floor\": 99999999999|Field 'floor' is out of range.",
            "\"active\": \"maybe\"|Field 'active' must be true or false.",
            "\"amenities\": [\"WHITEBOARD\", \"SOFA\"]|Field 'amenities[1]' must be one of WHITEBOARD, PROJECTOR, DISPLAY_SCREEN, MONITOR.",
            "\"amenities\": [null]|Field 'amenities[0]' must be one of WHITEBOARD, PROJECTOR, DISPLAY_SCREEN, MONITOR.",
            "\"amenities\": \"WHITEBOARD\"|Field 'amenities' must be an array.",
            "\"openingHours\": \"08:00-22:00\"|Field 'openingHours' must be an object.",
            "\"openingHours\": {\"opensAt\": \"8am\", \"closesAt\": \"22:00\"}|Field 'openingHours.opensAt' must be a time (HH:mm).",
            "\"openingHours\": {\"opensAt\": \"08:00\", \"closesAt\": \"24:00\"}|Field 'openingHours.closesAt' must be a time (HH:mm).",
            "\"name\": [\"West\"]|Field 'name' must be a string."})
    void aMemberOfTheWrongTypeIsNamedWithoutEchoingItsValue(String member, String detail) throws Exception {
        String body = "{\"code\": \"G9\", \"name\": \"Room\", \"floor\": 1, \"roomType\": \"GROUP\", "
                + "\"openingHours\": {\"opensAt\": \"08:00\", \"closesAt\": \"22:00\"}, " + member + "}";
        // A later member of the same name wins in Jackson, so the one under test replaces the default.

        MockHttpServletResponse response = perform(admin("POST", ROOMS).contentType(MediaType.APPLICATION_JSON).content(body));

        DocumentContext json = assertProblem(response, 400, "MALFORMED_REQUEST");
        assertThat(json.read("$.detail", String.class)).isEqualTo(detail);
        verifyNoInteractions(rooms);
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"{\"code\": ", "[]", "\"room\"", ""})
    void aBodyThatIsNoJsonObjectGetsTheGenericDetail(String body) throws Exception {
        MockHttpServletResponse response = perform(admin("POST", ROOMS).contentType(MediaType.APPLICATION_JSON).content(body));

        DocumentContext json = assertProblem(response, 400, "MALFORMED_REQUEST");
        assertThat(json.read("$.detail", String.class)).isEqualTo("The request body is missing or isn't valid JSON.");
        verifyNoInteractions(rooms);
    }

    // ---- Changing a room ----

    @Test
    void aRoomChangeReachesTheServiceNormalized() throws Exception {
        when(rooms.updateRoom(anyLong(), any(), any())).thenReturn(details(5, List.of()));

        MockHttpServletResponse response = perform(admin("PATCH", ROOMS + "/5").contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\": \" Renamed \", \"amenities\": [], \"description\": \"\", \"version\": 3}"));

        assertThat(response.getStatus()).isEqualTo(200);
        verify(rooms).updateRoom(5, new UpdateRoomRequest(null, "Renamed", null, null, "", null, Set.of(), 3L, null), ADMIN);
    }

    @Test
    void explicitNullsInARoomChangeStillKeepTheCurrentValues() throws Exception {
        // Strict reading changes nothing about partial updates: a member sent as null means the same as
        // one left out, and only an empty description removes it (see above).
        when(rooms.updateRoom(anyLong(), any(), any())).thenReturn(details(5, List.of()));

        MockHttpServletResponse response = perform(admin("PATCH", ROOMS + "/5").contentType(MediaType.APPLICATION_JSON)
                .content("""
                        {"code": null, "name": null, "floor": null, "roomType": null, "description": null,
                         "openingHours": null, "amenities": null, "active": null, "version": 3}"""));

        assertThat(response.getStatus()).isEqualTo(200);
        verify(rooms).updateRoom(5, new UpdateRoomRequest(null, null, null, null, null, null, null, 3L, null), ADMIN);
    }

    @Test
    void aRoomChangeWithoutAVersionOrWithAStatusIsRejected() throws Exception {
        MockHttpServletResponse response = perform(admin("PATCH", ROOMS + "/5").contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\": \"Renamed\", \"active\": false}"));

        DocumentContext json = assertProblem(response, 400, "VALIDATION_FAILED");
        assertThat(json.read("$.fieldErrors", List.class)).containsExactly(
                Map.of("field", "active", "message", "can't be changed here: use PATCH /api/v1/admin/rooms/<id>/status"),
                Map.of("field", "version", "message", "must not be null"));
        verifyNoInteractions(rooms);
    }

    @Test
    void aStaleVersionIsAConflict() throws Exception {
        when(rooms.updateRoom(anyLong(), any(), any())).thenThrow(new ResourceConflictException(
                ErrorCode.OPTIMISTIC_LOCK_CONFLICT, "Room 5 is at version 4, not 3: it was changed in the meantime."));

        MockHttpServletResponse response = perform(admin("PATCH", ROOMS + "/5").contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\": \"Renamed\", \"version\": 3}"));

        DocumentContext json = assertProblem(response, 409, "OPTIMISTIC_LOCK_CONFLICT");
        assertThat(json.read("$.detail", String.class)).isEqualTo("Room 5 is at version 4, not 3: it was changed in the meantime.");
    }

    @Test
    void aConcurrentUpdateDetectedByTheDatabaseIsAConflictToo() throws Exception {
        when(rooms.changeRoomStatus(anyLong(), any(), any()))
                .thenThrow(new ObjectOptimisticLockingFailureException(Room.class, 5L));

        MockHttpServletResponse response = perform(admin("PATCH", ROOMS + "/5/status").contentType(MediaType.APPLICATION_JSON)
                .content("{\"active\": false, \"version\": 3}"));

        assertProblem(response, 409, "OPTIMISTIC_LOCK_CONFLICT");
    }

    @Test
    void aStatusChangeNeedsTheStatusAndTheVersion() throws Exception {
        MockHttpServletResponse response = perform(admin("PATCH", ROOMS + "/5/status").contentType(MediaType.APPLICATION_JSON)
                .content("{}"));

        DocumentContext json = assertProblem(response, 400, "VALIDATION_FAILED");
        assertThat(json.read("$.fieldErrors", List.class)).containsExactly(
                Map.of("field", "active", "message", "must not be null"),
                Map.of("field", "version", "message", "must not be null"));
        verifyNoInteractions(rooms);
    }

    @Test
    void aStatusChangeReachesTheService() throws Exception {
        when(rooms.changeRoomStatus(anyLong(), any(), any())).thenReturn(details(5, List.of()));

        MockHttpServletResponse response = perform(admin("PATCH", ROOMS + "/5/status").contentType(MediaType.APPLICATION_JSON)
                .content("{\"active\": false, \"version\": 3}"));

        assertThat(response.getStatus()).isEqualTo(200);
        verify(rooms).changeRoomStatus(5, new UpdateRoomStatusRequest(false, 3L), ADMIN);
    }

    @Test
    void anUnknownRoomIs404() throws Exception {
        when(rooms.getRoom(99)).thenThrow(ResourceNotFoundException.of("Room", 99));

        DocumentContext json = assertProblem(perform(admin("GET", ROOMS + "/99")), 404, "RESOURCE_NOT_FOUND");
        assertThat(json.read("$.detail", String.class)).isEqualTo("Room 99 was not found.");
    }

    @ParameterizedTest
    @ValueSource(strings = {"/api/v1/admin/rooms/abc", "/api/v1/admin/rooms/1.5", "/api/v1/admin/rooms/99999999999999999999"})
    void aNonIntegerIdIs400(String path) throws Exception {
        assertProblem(perform(admin("GET", path)), 400, "INVALID_PARAMETER");
        verifyNoInteractions(rooms);
    }

    // ---- Seats ----

    @Test
    void newSeatsAreAnswered201InTheOrderOfTheRequest() throws Exception {
        when(rooms.addSeats(anyLong(), any(), any())).thenReturn(List.of(
                new AdminSeatResponse(31, 5, "B2", true, false, true, 0), new AdminSeatResponse(32, 5, "A10", false, true, true, 0)));

        MockHttpServletResponse response = perform(admin("POST", ROOMS + "/5/seats").contentType(MediaType.APPLICATION_JSON)
                .content("{\"seats\": [{\"label\": \"b2\", \"hasPowerOutlet\": true}, {\"label\": \"A10\", \"nearWindow\": true}]}"));

        assertThat(response.getStatus()).isEqualTo(201);
        assertThat(json(response).read("$[*].label", List.class)).containsExactly("B2", "A10");
        verify(rooms).addSeats(5, new CreateSeatsRequest(List.of(new CreateSeatsRequest.NewSeat("B2", true, null),
                new CreateSeatsRequest.NewSeat("A10", null, true))), ADMIN);
    }

    @Test
    void aBatchWithRepeatedOrInvalidLabelsIsRejectedAsAWhole() throws Exception {
        MockHttpServletResponse response = perform(admin("POST", ROOMS + "/5/seats").contentType(MediaType.APPLICATION_JSON)
                .content("{\"seats\": [{\"label\": \"A1\"}, null, {\"label\": \"a1\"}, {\"label\": \"A 2\"}]}"));

        DocumentContext json = assertProblem(response, 400, "VALIDATION_FAILED");
        assertThat(json.read("$.fieldErrors", List.class)).containsExactly(
                Map.of("field", "seats[1]", "message", "must not be null"),
                Map.of("field", "seats[2].label", "message", "repeats the label of seats[0]"),
                Map.of("field", "seats[3].label", "message", RoomInputRules.LABEL_FORMAT));
        verifyNoInteractions(rooms);
    }

    @ParameterizedTest
    @ValueSource(strings = {"{}", "{\"seats\": []}", "{\"seats\": null}"})
    void aBatchNeedsAtLeastOneSeat(String body) throws Exception {
        MockHttpServletResponse response = perform(admin("POST", ROOMS + "/5/seats").contentType(MediaType.APPLICATION_JSON)
                .content(body));

        DocumentContext json = assertProblem(response, 400, "VALIDATION_FAILED");
        assertThat(json.read("$.fieldErrors[0].field", String.class)).isEqualTo("seats");
        verifyNoInteractions(rooms);
    }

    @Test
    void aSeatChangeReachesTheServiceNormalized() throws Exception {
        when(rooms.updateSeat(anyLong(), any(), any())).thenReturn(new AdminSeatResponse(31, 5, "C3", false, false, false, 2));

        MockHttpServletResponse response = perform(admin("PATCH", "/api/v1/admin/seats/31").contentType(MediaType.APPLICATION_JSON)
                .content("{\"label\": \" c3 \", \"active\": false, \"version\": 1}"));

        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(object(response)).isEqualTo(Map.of("id", 31, "roomId", 5, "label", "C3",
                "hasPowerOutlet", false, "nearWindow", false, "active", false, "version", 2));
        verify(rooms).updateSeat(31, new UpdateSeatRequest("C3", null, null, false, 1L, null), ADMIN);
    }

    @Test
    void explicitNullsInASeatChangeStillKeepTheCurrentValues() throws Exception {
        when(rooms.updateSeat(anyLong(), any(), any())).thenReturn(new AdminSeatResponse(31, 5, "C3", false, false, true, 1));

        MockHttpServletResponse response = perform(admin("PATCH", "/api/v1/admin/seats/31").contentType(MediaType.APPLICATION_JSON)
                .content("{\"label\": null, \"hasPowerOutlet\": null, \"nearWindow\": null, \"active\": null, "
                        + "\"roomId\": null, \"version\": 1}"));

        assertThat(response.getStatus()).isEqualTo(200);
        verify(rooms).updateSeat(31, new UpdateSeatRequest(null, null, null, null, 1L, null), ADMIN);
    }

    @Test
    void aSeatCantBeMovedToAnotherRoom() throws Exception {
        MockHttpServletResponse response = perform(admin("PATCH", "/api/v1/admin/seats/31").contentType(MediaType.APPLICATION_JSON)
                .content("{\"roomId\": 6, \"version\": 1}"));

        DocumentContext json = assertProblem(response, 400, "VALIDATION_FAILED");
        assertThat(json.read("$.fieldErrors", List.class))
                .containsExactly(Map.of("field", "roomId", "message", "can't be changed: a seat stays in its room for life"));
        verifyNoInteractions(rooms);
    }

    // ---- Nothing is ever deleted ----

    @ParameterizedTest(name = "{0} {1}")
    @CsvSource({"DELETE, /api/v1/admin/rooms/5", "PUT, /api/v1/admin/rooms/5", "POST, /api/v1/admin/rooms/5",
            "DELETE, /api/v1/admin/rooms/5/seats", "DELETE, /api/v1/admin/seats/31", "GET, /api/v1/admin/seats/31",
            "PUT, /api/v1/admin/seats/31"})
    void thereIsNoWayToDeleteOrReplace(String method, String path) throws Exception {
        MockHttpServletResponse response = perform(admin(method, path).contentType(MediaType.APPLICATION_JSON).content("{}"));

        assertProblem(response, 405, "METHOD_NOT_ALLOWED");
        verifyNoInteractions(rooms);
    }

    // ---- Representation ----

    @Test
    void aRoomIsRepresentedWithItsStatusSeatsVersionAndTimestamps() throws Exception {
        when(rooms.getRoom(5)).thenReturn(details(5, List.of(new AdminSeatResponse(31, 5, "A1", true, true, false, 1))));

        MockHttpServletResponse response = perform(admin("GET", ROOMS + "/5"));

        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(object(response)).isEqualTo(Map.ofEntries(
                Map.entry("id", 5),
                Map.entry("code", "L2-Q05"),
                Map.entry("name", "West Reading Room"),
                Map.entry("floor", 2),
                Map.entry("roomType", "QUIET"),
                Map.entry("description", "Desks by the west windows."),
                Map.entry("openingHours", Map.of("opensAt", "08:00:00", "closesAt", "22:00:00")),
                Map.entry("amenities", List.of("WHITEBOARD", "PROJECTOR")),
                Map.entry("active", false),
                Map.entry("totalSeats", 1),
                Map.entry("activeSeats", 0),
                Map.entry("seats", List.of(Map.of("id", 31, "roomId", 5, "label", "A1", "hasPowerOutlet", true,
                        "nearWindow", true, "active", false, "version", 1))),
                Map.entry("version", 3),
                Map.entry("createdAt", "2026-11-10T15:30:00.123456Z"),
                Map.entry("updatedAt", "2026-11-11T09:15:00Z")));
    }

    // ---- Helpers ----

    private static AdminRoomDetailsResponse details(long id, List<AdminSeatResponse> seats) {
        long active = seats.stream().filter(AdminSeatResponse::active).count();
        return new AdminRoomDetailsResponse(id, "L2-Q05", "West Reading Room", 2, RoomType.QUIET,
                "Desks by the west windows.", new OpeningHours(LocalTime.of(8, 0), LocalTime.of(22, 0)),
                Set.of(Amenity.PROJECTOR, Amenity.WHITEBOARD), false, seats.size(), active, seats, 3, CREATED, UPDATED);
    }

    private MockHttpServletRequestBuilder admin(String method, String path) {
        return request(method, path).header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken);
    }

    private static MockHttpServletRequestBuilder request(String method, String path) {
        return MockMvcRequestBuilders.request(HttpMethod.valueOf(method), path);
    }

    private MockHttpServletResponse perform(MockHttpServletRequestBuilder request) throws Exception {
        return mockMvc.perform(request).andReturn().getResponse();
    }

    private static DocumentContext assertProblem(MockHttpServletResponse response, int status, String code) throws Exception {
        assertThat(response.getStatus()).as(body(response)).isEqualTo(status);
        assertThat(MediaType.parseMediaType(response.getContentType()).equalsTypeAndSubtype(MediaType.APPLICATION_PROBLEM_JSON))
                .isTrue();
        DocumentContext json = json(response);
        assertThat(json.read("$.code", String.class)).isEqualTo(code);
        return json;
    }

    private static DocumentContext json(MockHttpServletResponse response) throws Exception {
        return JsonPath.parse(body(response));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> object(MockHttpServletResponse response) throws Exception {
        return json(response).read("$", Map.class);
    }

    private static String body(MockHttpServletResponse response) throws Exception {
        return response.getContentAsString(StandardCharsets.UTF_8);
    }
}

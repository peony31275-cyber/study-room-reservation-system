package com.studyroom.room;

import static com.studyroom.room.Amenity.PROJECTOR;
import static com.studyroom.room.Amenity.WHITEBOARD;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.jayway.jsonpath.DocumentContext;
import com.jayway.jsonpath.JsonPath;
import com.studyroom.common.error.ResourceNotFoundException;
import com.studyroom.security.JwtConfig;
import com.studyroom.security.SecurityConfig;
import com.studyroom.security.TokenService;
import com.studyroom.support.TestClockConfiguration;
import com.studyroom.user.AccountStatus;
import com.studyroom.user.Role;
import com.studyroom.user.UserService;
import java.nio.charset.StandardCharsets;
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
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;

/**
 * The room endpoints' HTTP contract in a web slice, with the application's real security
 * configuration and a mocked service: how parameters are bound and defaulted, every way they're
 * rejected (always before the service is called), and the JSON of each response.
 * {@code RoomBrowsingIT} covers the same endpoints against PostgreSQL.
 */
@WebMvcTest(controllers = RoomController.class)
@Import({SecurityConfig.class, JwtConfig.class, TokenService.class, TestClockConfiguration.class})
class RoomControllerTest {

    private static final long USER_ID = 42;
    private static final String ROOMS = "/api/v1/rooms";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private TokenService tokens;

    @MockitoBean
    private RoomBrowsingService rooms;

    /** The account lookup behind every token: a student, enabled. */
    @MockitoBean
    private UserService users;

    private String token;

    @BeforeEach
    void signInAndAnswerWithEmptyPages() {
        when(users.findAccountStatus(USER_ID)).thenReturn(Optional.of(new AccountStatus(USER_ID, Role.STUDENT, true)));
        token = tokens.issue(USER_ID, Role.STUDENT).value();
        when(rooms.search(any(), anyInt(), anyInt(), any())).thenAnswer(call ->
                new PageImpl<RoomSummaryResponse>(List.of(), PageRequest.of(call.getArgument(1), call.getArgument(2)), 0));
    }

    // ---- Binding and defaults ----

    @Test
    void aSearchWithoutParametersFindsEveryActiveRoomOnTheFirstPageOfTenByCode() throws Exception {
        MockHttpServletResponse response = perform(get(ROOMS));

        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(json(response).read("$", Map.class))
                .isEqualTo(Map.of("content", List.of(), "page", 0, "size", 10, "totalElements", 0, "totalPages", 0));
        verify(rooms).search(RoomSearchCriteria.ANY, 0, 10, new RoomSort(RoomSort.Field.CODE, Sort.Direction.ASC));
    }

    @Test
    void everyFilterReachesTheService() throws Exception {
        MockHttpServletResponse response = perform(get(ROOMS)
                .param("floor", "2")
                .param("type", "QUIET")
                .param("amenity", "WHITEBOARD", "PROJECTOR")
                .param("minSeats", "10")
                .param("page", "1")
                .param("size", "5")
                .param("sort", "name,desc"));

        assertThat(response.getStatus()).isEqualTo(200);
        verify(rooms).search(new RoomSearchCriteria(2, RoomType.QUIET, Set.of(WHITEBOARD, PROJECTOR), 10), 1, 5,
                new RoomSort(RoomSort.Field.NAME, Sort.Direction.DESC));
    }

    @Test
    void amenitiesMayAlsoBeGivenCommaSeparatedInOneParameter() throws Exception {
        assertThat(perform(get(ROOMS).param("amenity", "PROJECTOR,WHITEBOARD")).getStatus()).isEqualTo(200);

        verify(rooms).search(new RoomSearchCriteria(null, null, Set.of(WHITEBOARD, PROJECTOR), null), 0, 10,
                new RoomSort(RoomSort.Field.CODE, Sort.Direction.ASC));
    }

    @Test
    void aRepeatedAmenityCountsOnce() throws Exception {
        assertThat(perform(get(ROOMS).param("amenity", "WHITEBOARD", "WHITEBOARD")).getStatus()).isEqualTo(200);

        verify(rooms).search(new RoomSearchCriteria(null, null, Set.of(WHITEBOARD), null), 0, 10,
                new RoomSort(RoomSort.Field.CODE, Sort.Direction.ASC));
    }

    @Test
    void emptyParametersMeanNoFilterAndTheDefaults() throws Exception {
        MockHttpServletResponse response = perform(get(ROOMS)
                .param("floor", "").param("type", "").param("amenity", "").param("minSeats", "")
                .param("page", "").param("size", "").param("sort", ""));

        assertThat(response.getStatus()).isEqualTo(200);
        verify(rooms).search(RoomSearchCriteria.ANY, 0, 10, new RoomSort(RoomSort.Field.CODE, Sort.Direction.ASC));
    }

    @Test
    void unknownParametersAreIgnored() throws Exception {
        MockHttpServletResponse response = perform(get(ROOMS).param("colour", "red").param("orderBy", "id"));

        assertThat(response.getStatus()).isEqualTo(200);
        verify(rooms).search(RoomSearchCriteria.ANY, 0, 10, new RoomSort(RoomSort.Field.CODE, Sort.Direction.ASC));
    }

    @ParameterizedTest(name = "sort={0}")
    @ValueSource(strings = {"name", "name,asc", "name,desc", "code", "code,asc", "code,desc", "floor", "floor,asc",
            "floor,desc", "type", "type,asc", "type,desc"})
    void everyAllowListedSortIsAccepted(String sort) throws Exception {
        assertThat(perform(get(ROOMS).param("sort", sort)).getStatus()).isEqualTo(200);

        verify(rooms).search(RoomSearchCriteria.ANY, 0, 10, RoomSort.parse(sort));
    }

    @Test
    void theLargestPageSizeIsAccepted() throws Exception {
        assertThat(perform(get(ROOMS).param("size", "50").param("page", "10000")).getStatus()).isEqualTo(200);

        verify(rooms).search(RoomSearchCriteria.ANY, 10000, 50, new RoomSort(RoomSort.Field.CODE, Sort.Direction.ASC));
    }

    // ---- Rejected parameters ----

    @ParameterizedTest(name = "{0}={1}")
    @CsvSource(delimiter = '|', value = {
            "size|51|must be less than or equal to 50",
            "size|0|must be greater than or equal to 1",
            "size|-5|must be greater than or equal to 1",
            "page|-1|must be greater than or equal to 0",
            "page|10001|must be less than or equal to 10000",
            "minSeats|-1|must be greater than or equal to 0",
            "floor|32768|must be less than or equal to 32767",
            "floor|-32769|must be greater than or equal to -32768"})
    void outOfRangeValuesAreRejectedWithTheirField(String parameter, String value, String message) throws Exception {
        MockHttpServletResponse response = perform(get(ROOMS).param(parameter, value));

        DocumentContext json = assertProblem(response, 400, "VALIDATION_FAILED", ROOMS);
        assertThat(json.read("$.fieldErrors", List.class)).containsExactly(Map.of("field", parameter, "message", message));
        verifyNoInteractions(rooms);
    }

    @Test
    void everyInvalidParameterIsReportedAtOnce() throws Exception {
        MockHttpServletResponse response = perform(get(ROOMS).param("size", "0").param("page", "-1").param("sort", "price"));

        DocumentContext json = assertProblem(response, 400, "VALIDATION_FAILED", ROOMS);
        assertThat(json.read("$.fieldErrors", List.class)).containsExactly(
                Map.of("field", "page", "message", "must be greater than or equal to 0"),
                Map.of("field", "size", "message", "must be greater than or equal to 1"),
                Map.of("field", "sort", "message", RoomSort.INVALID_MESSAGE));
    }

    @ParameterizedTest(name = "sort=\"{0}\"")
    @ValueSource(strings = {"price", "id", "createdAt", "roomType", "NAME", "name,DESC", "name,", ",asc", "name,asc,floor",
            "name desc", "name;DROP TABLE room", "name) desc, (select 1"})
    void unsupportedSortsAreRejectedBeforeAnyQuery(String sort) throws Exception {
        MockHttpServletResponse response = perform(get(ROOMS).param("sort", sort));

        DocumentContext json = assertProblem(response, 400, "VALIDATION_FAILED", ROOMS);
        assertThat(json.read("$.fieldErrors", List.class))
                .containsExactly(Map.of("field", "sort", "message", RoomSort.INVALID_MESSAGE));
        verifyNoInteractions(rooms);
    }

    @Test
    void aRejectedSortIsNeverEchoed() throws Exception {
        MockHttpServletResponse response = perform(get(ROOMS).param("sort", "name; DROP TABLE room"));

        assertProblem(response, 400, "VALIDATION_FAILED", ROOMS);
        assertThat(body(response)).doesNotContain("DROP", "TABLE");
    }

    @ParameterizedTest(name = "{0}={1}")
    @CsvSource(delimiter = '|', value = {
            "page|abc|an integer",
            "page|1.5|an integer",
            "size|ten|an integer",
            "floor|two|an integer",
            "minSeats|many|an integer",
            "type|quiet|one of QUIET, GROUP, COMPUTER",
            "type|LIBRARY|one of QUIET, GROUP, COMPUTER",
            "amenity|SAUNA|one of WHITEBOARD, PROJECTOR, DISPLAY_SCREEN, MONITOR",
            "amenity|whiteboard|one of WHITEBOARD, PROJECTOR, DISPLAY_SCREEN, MONITOR"})
    void valuesOfTheWrongTypeAreRejectedWithTheExpectedType(String parameter, String value, String expected)
            throws Exception {
        MockHttpServletResponse response = perform(get(ROOMS).param(parameter, value));

        DocumentContext json = assertProblem(response, 400, "INVALID_PARAMETER", ROOMS);
        assertThat(json.read("$.detail", String.class)).isEqualTo("Parameter '" + parameter + "' must be " + expected + ".");
        assertThat(body(response)).doesNotContain(value, "java.", "Exception");
        verifyNoInteractions(rooms);
    }

    @Test
    void oneInvalidAmenityAmongValidOnesIsEnough() throws Exception {
        MockHttpServletResponse response = perform(get(ROOMS).param("amenity", "WHITEBOARD", "SAUNA"));

        assertProblem(response, 400, "INVALID_PARAMETER", ROOMS);
        verifyNoInteractions(rooms);
    }

    // ---- Responses ----

    @Test
    void searchResultsCarryTheRoomsAndThePageMetadata() throws Exception {
        RoomSummaryResponse room = new RoomSummaryResponse(7, "Q-201", "Quiet Loft", 2, RoomType.QUIET,
                new OpeningHours(LocalTime.of(9, 0), LocalTime.of(21, 0)), Set.of(PROJECTOR, WHITEBOARD), 10);
        // doReturn: stubbing with when() would call the default answer above with a page size of 0.
        doReturn(new PageImpl<>(List.of(room), PageRequest.of(1, 2), 5)).when(rooms).search(any(), anyInt(), anyInt(), any());

        MockHttpServletResponse response = perform(get(ROOMS).param("page", "1").param("size", "2"));

        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(MediaType.parseMediaType(response.getContentType()).isCompatibleWith(MediaType.APPLICATION_JSON)).isTrue();
        assertThat(json(response).read("$", Map.class)).isEqualTo(Map.of(
                "content", List.of(Map.of(
                        "id", 7,
                        "code", "Q-201",
                        "name", "Quiet Loft",
                        "floor", 2,
                        "roomType", "QUIET",
                        "openingHours", Map.of("opensAt", "09:00:00", "closesAt", "21:00:00"),
                        "amenities", List.of("WHITEBOARD", "PROJECTOR"),
                        "activeSeats", 10)),
                "page", 1,
                "size", 2,
                "totalElements", 5,
                "totalPages", 3));
    }

    @Test
    void aRoomIsReturnedWithItsSeatCountsAndNothingElse() throws Exception {
        when(rooms.getRoom(7)).thenReturn(new RoomDetailsResponse(7, "Q-201", "Quiet Loft", 2, RoomType.QUIET,
                "Quiet desks under the roof.", new OpeningHours(LocalTime.of(9, 0), LocalTime.of(21, 30)), Set.of(WHITEBOARD), 12, 10));

        MockHttpServletResponse response = perform(get(ROOMS + "/7"));

        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(json(response).read("$", Map.class)).isEqualTo(Map.of(
                "id", 7,
                "code", "Q-201",
                "name", "Quiet Loft",
                "floor", 2,
                "roomType", "QUIET",
                "description", "Quiet desks under the roof.",
                "openingHours", Map.of("opensAt", "09:00:00", "closesAt", "21:30:00"),
                "amenities", List.of("WHITEBOARD"),
                "totalSeats", 12,
                "activeSeats", 10));
    }

    @Test
    void aRoomsSeatsAreReturnedAsAList() throws Exception {
        when(rooms.getActiveSeats(7)).thenReturn(List.of(
                new SeatResponse(70, "A1", true, true, true), new SeatResponse(71, "A2", false, true, true)));

        MockHttpServletResponse response = perform(get(ROOMS + "/7/seats"));

        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(json(response).read("$", List.class)).isEqualTo(List.of(
                Map.of("id", 70, "label", "A1", "hasPowerOutlet", true, "nearWindow", true, "active", true),
                Map.of("id", 71, "label", "A2", "hasPowerOutlet", false, "nearWindow", true, "active", true)));
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {ROOMS + "/404", ROOMS + "/404/seats"})
    void aRoomTheServiceDoesNotFindIs404(String path) throws Exception {
        when(rooms.getRoom(404)).thenThrow(ResourceNotFoundException.of("Room", 404));
        when(rooms.getActiveSeats(404)).thenThrow(ResourceNotFoundException.of("Room", 404));

        DocumentContext json = assertProblem(perform(get(path)), 404, "RESOURCE_NOT_FOUND", path);
        assertThat(json.read("$.detail", String.class)).isEqualTo("Room 404 was not found.");
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {ROOMS + "/abc", ROOMS + "/abc/seats", ROOMS + "/1.5", ROOMS + "/99999999999999999999"})
    void anIdThatIsNotAnIntegerIs400(String path) throws Exception {
        DocumentContext json = assertProblem(perform(get(path)), 400, "INVALID_PARAMETER", path);
        assertThat(json.read("$.detail", String.class)).isEqualTo("Parameter 'id' must be an integer.");
        verifyNoInteractions(rooms);
    }

    // ---- Access ----

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {ROOMS, ROOMS + "/7", ROOMS + "/7/seats"})
    void everyEndpointNeedsAnAccessToken(String path) throws Exception {
        MockHttpServletResponse response = mockMvc.perform(MockMvcRequestBuilders.get(path)).andReturn().getResponse();

        assertProblem(response, 401, "AUTHENTICATION_REQUIRED", path);
        assertThat(response.getHeader(HttpHeaders.WWW_AUTHENTICATE)).isEqualTo("Bearer");
        verifyNoInteractions(rooms);
    }

    @ParameterizedTest(name = "{0} {1}")
    @CsvSource({"POST, /api/v1/rooms", "PUT, /api/v1/rooms/7", "PATCH, /api/v1/rooms/7", "DELETE, /api/v1/rooms/7",
            "POST, /api/v1/rooms/7/seats"})
    void theEndpointsAreReadOnly(String method, String path) throws Exception {
        MockHttpServletResponse response = perform(MockMvcRequestBuilders.request(HttpMethod.valueOf(method), path)
                .contentType(MediaType.APPLICATION_JSON).content("{}"));

        assertProblem(response, 405, "METHOD_NOT_ALLOWED", path);
        verifyNoInteractions(rooms);
    }

    // ---- Helpers ----

    private static MockHttpServletRequestBuilder get(String path) {
        return MockMvcRequestBuilders.get(path);
    }

    /** Sends the request with the student's token. */
    private MockHttpServletResponse perform(MockHttpServletRequestBuilder request) throws Exception {
        return mockMvc.perform(request.header(HttpHeaders.AUTHORIZATION, "Bearer " + token)).andReturn().getResponse();
    }

    private static DocumentContext assertProblem(MockHttpServletResponse response, int status, String code, String instance)
            throws Exception {
        assertThat(response.getStatus()).as(body(response)).isEqualTo(status);
        assertThat(MediaType.parseMediaType(response.getContentType()).equalsTypeAndSubtype(MediaType.APPLICATION_PROBLEM_JSON))
                .isTrue();
        DocumentContext json = json(response);
        assertThat(json.read("$.code", String.class)).isEqualTo(code);
        assertThat(json.read("$.instance", String.class)).isEqualTo(instance);
        return json;
    }

    private static DocumentContext json(MockHttpServletResponse response) throws Exception {
        return JsonPath.parse(body(response));
    }

    private static String body(MockHttpServletResponse response) throws Exception {
        return response.getContentAsString(StandardCharsets.UTF_8);
    }
}

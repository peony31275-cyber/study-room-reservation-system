package com.studyroom.reservation;

import static com.studyroom.support.BookingApi.ADMIN_RESERVATIONS;
import static com.studyroom.support.BookingApi.MY_RESERVATIONS;
import static com.studyroom.support.BookingApi.RESERVATIONS;
import static com.studyroom.support.BookingApi.encode;
import static com.studyroom.support.BookingFixture.MAIN;
import static com.studyroom.support.BookingFixture.SPARE;
import static org.assertj.core.api.Assertions.assertThat;

import com.jayway.jsonpath.DocumentContext;
import com.studyroom.security.TokenService;
import com.studyroom.support.BookingApi;
import com.studyroom.support.BookingApiTest;
import com.studyroom.support.BookingFixture;
import com.studyroom.support.BookingFixture.Catalog;
import com.studyroom.user.TestUsers;
import com.studyroom.user.TestUsers.TestUser;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Reading reservations over real HTTP: a student's own list and details, never anyone else's, with
 * paging, sorting and filters; and the administrators' search across every user.
 *
 * <p>Each test books, as {@link #bookTheWeek}, three reservations for each of two students, and
 * writes a little history with plain SQL.
 */
@BookingApiTest
class ReservationListsIT {

    @LocalServerPort
    private int port;

    @Autowired
    private BookingFixture fixture;

    @Autowired
    private TestUsers testUsers;

    @Autowired
    private TokenService tokens;

    @Autowired
    private JdbcTemplate jdbc;

    private BookingApi api;
    private Catalog catalog;
    private TestUser alice;
    private TestUser bob;
    /** Alice's reservations in the order they were made: day 1 on M1, day 3 on M2, day 2 on S1; then a cancelled one. */
    private List<Long> alices;
    private List<Long> bobs;

    @BeforeEach
    void bookTheWeek() {
        catalog = fixture.reset();
        api = new BookingApi(port, tokens, fixture);
        alice = testUsers.student();
        bob = testUsers.student();
        alices = new ArrayList<>();
        bobs = new ArrayList<>();
        alices.add(bookAndTick(alice, catalog.seat(MAIN, "M1"), 1, "10:00", "12:00"));
        alices.add(bookAndTick(alice, catalog.seat(MAIN, "M2"), 3, "10:00", "12:00"));
        alices.add(bookAndTick(alice, catalog.seat(SPARE, "S1"), 2, "14:00", "15:00"));
        alices.add(fixture.insertReservation(alice.id(), catalog.seat(MAIN, "M3"), fixture.at(-2, "10:00"),
                fixture.at(-2, "11:00"), "COMPLETED"));
        bobs.add(bookAndTick(bob, catalog.seat(MAIN, "M1"), 1, "12:00", "13:00"));
        bobs.add(bookAndTick(bob, catalog.seat(SPARE, "S2"), 2, "14:00", "15:00"));
        long bobsCancelled = bookAndTick(bob, catalog.seat(MAIN, "M4"), 4, "09:00", "10:00");
        api.cancel(bob, bobsCancelled).expect(200);
        bobs.add(bobsCancelled);
    }

    // ---- A student's own list ----

    @Test
    void aStudentsListHoldsTheirOwnReservationsOnlyNewestStartFirst() {
        DocumentContext page = api.get(alice, MY_RESERVATIONS).expect(200);

        assertThat(ids(page)).containsExactly(alices.get(1), alices.get(2), alices.get(0), alices.get(3));
        assertThat(page.read("$.totalElements", Integer.class)).isEqualTo(4);
        assertThat(page.read("$.page", Integer.class)).isZero();
        assertThat(page.read("$.size", Integer.class)).isEqualTo(10);
        assertThat(ids(api.get(bob, MY_RESERVATIONS).expect(200))).containsExactlyInAnyOrderElementsOf(bobs);
    }

    @Test
    void eachEntryCarriesTheRoomAndTheSeatButNothingAboutTheOwnersAccount() {
        DocumentContext page = api.get(alice, MY_RESERVATIONS + "?size=1").expect(200);

        Map<String, Object> first = page.read("$.content[0]");
        assertThat(first).containsOnlyKeys("id", "status", "startTime", "endTime", "room", "seat", "createdAt",
                "checkedInAt", "cancelledAt", "cancelledBy", "cancellationReason", "version");
        assertThat(first.get("room")).isEqualTo(Map.of("id", (int) catalog.room(MAIN), "code", MAIN, "name", "Room " + MAIN,
                "floor", 1));
        assertThat(first.get("seat")).isEqualTo(Map.of("id", (int) catalog.seat(MAIN, "M2"), "label", "M2"));
        assertThat(page.jsonString()).doesNotContain(alice.email(), "password", "userId");
    }

    @Test
    void anotherStudentsReservationCannotBeReadByChangingTheId() {
        long bobsId = bobs.get(0);

        assertThat(api.get(alice, RESERVATIONS + "/" + bobsId).problem(404, "RESOURCE_NOT_FOUND").read("$.detail", String.class))
                .isEqualTo("Reservation " + bobsId + " was not found.");
        assertThat(api.get(alice, RESERVATIONS + "/999999").problem(404, "RESOURCE_NOT_FOUND").read("$.detail", String.class))
                .isEqualTo("Reservation 999999 was not found.");
        assertThat(api.get(bob, RESERVATIONS + "/" + bobsId).expect(200).read("$.id", Long.class)).isEqualTo(bobsId);
    }

    @Test
    void theListIsPagedAndSortedByTheAllowedFieldsWithTiesBrokenById() {
        assertThat(ids(api.get(alice, MY_RESERVATIONS + "?size=3").expect(200)))
                .containsExactly(alices.get(1), alices.get(2), alices.get(0));
        DocumentContext second = api.get(alice, MY_RESERVATIONS + "?size=3&page=1").expect(200);
        assertThat(ids(second)).containsExactly(alices.get(3));
        assertThat(second.read("$.totalPages", Integer.class)).isEqualTo(2);
        assertThat(ids(api.get(alice, MY_RESERVATIONS + "?sort=startTime,asc").expect(200)))
                .containsExactly(alices.get(3), alices.get(0), alices.get(2), alices.get(1));
        // Booked a minute apart, in this order; the history row was written last.
        assertThat(ids(api.get(alice, MY_RESERVATIONS + "?sort=createdAt").expect(200)))
                .containsExactly(alices.get(0), alices.get(1), alices.get(2), alices.get(3));
        assertThat(ids(api.get(alice, MY_RESERVATIONS + "?page=5").expect(200))).isEmpty();
    }

    @Test
    void statusAndTimeFiltersNarrowTheList() {
        assertThat(ids(api.get(alice, MY_RESERVATIONS + "?status=COMPLETED").expect(200))).containsExactly(alices.get(3));
        assertThat(ids(api.get(bob, MY_RESERVATIONS + "?status=CANCELLED&status=COMPLETED").expect(200)))
                .containsExactly(bobs.get(2));
        // The ones still to come: everything that ends after now.
        String now = encode(fixture.iso(fixture.clock().instant()));
        assertThat(ids(api.get(alice, MY_RESERVATIONS + "?from=" + now + "&status=CONFIRMED").expect(200)))
                .containsExactly(alices.get(1), alices.get(2), alices.get(0));
        // Overlapping a window: day 2 only. A reservation that ends at "from" isn't in it.
        String from = encode(fixture.iso(fixture.at(2, "00:00")));
        String to = encode(fixture.iso(fixture.at(3, "00:00")));
        assertThat(ids(api.get(alice, MY_RESERVATIONS + "?from=" + from + "&to=" + to).expect(200)))
                .containsExactly(alices.get(2));
        String endOfFirst = encode(fixture.iso(fixture.at(1, "12:00")));
        assertThat(ids(api.get(alice, MY_RESERVATIONS + "?from=" + endOfFirst + "&to=" + to).expect(200)))
                .containsExactly(alices.get(2));
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '|', value = {
            "size=51|VALIDATION_FAILED",
            "size=0|VALIDATION_FAILED",
            "page=-1|VALIDATION_FAILED",
            "sort=userId|VALIDATION_FAILED",
            "sort=startTime,up|VALIDATION_FAILED",
            "status=PENDING|INVALID_PARAMETER",
            "from=tomorrow|INVALID_PARAMETER",
            "from=2026-11-11T10:00:00|INVALID_PARAMETER"})
    void invalidListParametersAreRefused(String query, String code) {
        api.get(alice, MY_RESERVATIONS + "?" + query).problem(400, code);
    }

    @Test
    void aWindowThatEndsBeforeItStartsIsRefused() {
        String from = encode(fixture.iso(fixture.at(2, "00:00")));

        api.get(alice, MY_RESERVATIONS + "?from=" + from + "&to=" + from).problem(400, "INVALID_TIME_RANGE");
    }

    @Test
    void reservationsStayInTheListAfterTheirSeatOrRoomLeavesService() {
        jdbc.update("UPDATE seat SET active = FALSE WHERE id = ?", catalog.seat(MAIN, "M2"));
        jdbc.update("UPDATE room SET active = FALSE WHERE id = ?", catalog.room(SPARE));

        DocumentContext page = api.get(alice, MY_RESERVATIONS).expect(200);

        assertThat(ids(page)).hasSize(4);
        assertThat(page.read("$.content[*].seat.label", List.class)).containsExactly("M2", "S1", "M1", "M3");
    }

    // ---- The administrators' search ----

    @Test
    void administratorsSeeEveryUsersReservationsWithTheirOwners() {
        DocumentContext page = api.get(testUsers.admin(), ADMIN_RESERVATIONS + "?size=50").expect(200);

        assertThat(page.read("$.totalElements", Integer.class)).isEqualTo(7);
        Map<String, Object> first = page.read("$.content[0]");
        assertThat(first).containsOnlyKeys("id", "status", "startTime", "endTime", "room", "seat", "owner", "createdAt",
                "updatedAt", "checkedInAt", "cancelledAt", "cancelledByUserId", "cancellationReason", "version");
        assertThat(page.read("$.content[?(@.id == " + alices.get(0) + ")].owner", List.class))
                .containsExactly(Map.of("id", (int) alice.id(), "fullName", "Fixture STUDENT", "email", alice.email()));
        assertThat(page.read("$.content[?(@.id == " + bobs.get(2) + ")].cancelledByUserId", List.class))
                .containsExactly((int) bob.id());
        assertThat(page.jsonString()).doesNotContainIgnoringCase("password");
    }

    @Test
    void administratorsFilterByUserRoomSeatStatusAndTime() {
        TestUser admin = testUsers.admin();

        assertThat(ids(api.get(admin, ADMIN_RESERVATIONS + "?userId=" + bob.id()).expect(200)))
                .containsExactlyInAnyOrderElementsOf(bobs);
        assertThat(ids(api.get(admin, ADMIN_RESERVATIONS + "?roomId=" + catalog.room(SPARE)).expect(200)))
                .containsExactlyInAnyOrder(alices.get(2), bobs.get(1));
        assertThat(ids(api.get(admin, ADMIN_RESERVATIONS + "?seatId=" + catalog.seat(MAIN, "M1") + "&sort=startTime,asc")
                .expect(200))).containsExactly(alices.get(0), bobs.get(0));
        assertThat(ids(api.get(admin, ADMIN_RESERVATIONS + "?status=CANCELLED").expect(200))).containsExactly(bobs.get(2));
        // What would block deactivating BK-MAIN now: its active reservations that haven't ended.
        String now = encode(fixture.iso(fixture.clock().instant()));
        assertThat(ids(api.get(admin, ADMIN_RESERVATIONS + "?roomId=" + catalog.room(MAIN)
                + "&status=CONFIRMED&status=CHECKED_IN&from=" + now).expect(200)))
                .containsExactlyInAnyOrder(alices.get(0), alices.get(1), bobs.get(0));
        assertThat(ids(api.get(admin, ADMIN_RESERVATIONS + "?userId=" + alice.id() + "&roomId=" + catalog.room(SPARE))
                .expect(200))).containsExactly(alices.get(2));
        assertThat(ids(api.get(admin, ADMIN_RESERVATIONS + "?userId=999999").expect(200))).isEmpty();
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '|', value = {"userId=0|VALIDATION_FAILED", "roomId=-1|VALIDATION_FAILED",
            "seatId=abc|INVALID_PARAMETER", "size=100|VALIDATION_FAILED", "sort=owner|VALIDATION_FAILED"})
    void invalidSearchParametersAreRefused(String query, String code) {
        api.get(testUsers.admin(), ADMIN_RESERVATIONS + "?" + query).problem(400, code);
    }

    // ---- Helpers ----

    /** Books, then moves the clock on a minute, so that creation times differ. */
    private long bookAndTick(TestUser user, long seatId, int day, String start, String end) {
        long id = api.booked(user, seatId, fixture.at(day, start), fixture.at(day, end));
        fixture.clock().advanceBy(Duration.ofMinutes(1));
        return id;
    }

    private static List<Long> ids(DocumentContext page) {
        List<Number> ids = page.read("$.content[*].id");
        return ids.stream().map(Number::longValue).toList();
    }
}

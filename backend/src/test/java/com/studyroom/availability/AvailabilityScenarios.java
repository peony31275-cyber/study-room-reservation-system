package com.studyroom.availability;

import static com.studyroom.support.BookingFixture.CLOSED;
import static com.studyroom.support.BookingFixture.EMPTY;
import static com.studyroom.support.BookingFixture.MAIN;
import static org.assertj.core.api.Assertions.assertThat;

import com.jayway.jsonpath.DocumentContext;
import com.studyroom.security.TokenService;
import com.studyroom.support.ApiClient.Reply;
import com.studyroom.support.BookingApi;
import com.studyroom.support.BookingFixture;
import com.studyroom.support.BookingFixture.Catalog;
import com.studyroom.support.SqlStatementRecorder;
import com.studyroom.user.TestUsers;
import com.studyroom.user.TestUsers.TestUser;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;

/**
 * Seat availability for an interval over real HTTP: which active seats of an active room have no
 * active reservation overlapping it, with half-open intervals, every status, inactive rooms and
 * retired seats; the interval's validation; that availability is only informational; and the SQL
 * behind it (three statements, however many seats and reservations).
 *
 * <p>Every scenario runs twice: as {@link AvailabilityIT}, with caching off, and as
 * {@link CachedAvailabilityIT}, through the Redis cache, where each one must come out exactly the
 * same. In both, each test's rooms are new ({@link BookingFixture#reset()}), so its first lookup of
 * an interval is a miss.
 */
abstract class AvailabilityScenarios {

    @LocalServerPort
    private int port;

    @Autowired
    private BookingFixture fixture;

    @Autowired
    private TestUsers testUsers;

    @Autowired
    private TokenService tokens;

    @Autowired
    private AvailabilityService service;

    private BookingApi api;
    private Catalog catalog;
    private TestUser student;
    private Instant ten;
    private Instant noon;

    @BeforeEach
    void startFromTheCatalog() {
        catalog = fixture.reset();
        api = new BookingApi(port, tokens, fixture);
        student = testUsers.student();
        ten = fixture.at(1, "10:00");
        noon = fixture.at(1, "12:00");
    }

    @Test
    void theFreeSeatsAreTheActiveSeatsWithoutAnOverlappingActiveReservation() {
        api.booked(testUsers.student(), seat("M1"), ten, noon);                                   // the same interval
        api.booked(testUsers.student(), seat("M2"), fixture.at(1, "11:30"), fixture.at(1, "13:00")); // overlaps its end
        api.booked(testUsers.student(), seat("M3"), fixture.at(1, "08:00"), fixture.at(1, "10:00")); // ends at its start
        api.booked(testUsers.student(), seat("M4"), noon, fixture.at(1, "13:00"));                // starts at its end
        TestUser holder = testUsers.student();
        long cancelled = api.booked(holder, seat("M5"), ten, noon);
        api.cancel(holder, cancelled).expect(200);                                                 // cancelled: frees it

        DocumentContext availability = api.availability(student, catalog.room(MAIN), ten, noon).expect(200);

        assertThat(availability.read("$.availableSeats[*].label", List.class))
                .containsExactly("M3", "M4", "M5", "M6", "M7", "M8");
        assertThat(availability.read("$.activeSeats", Integer.class)).isEqualTo(8);
        assertThat(availability.read("$.roomId", Long.class)).isEqualTo(catalog.room(MAIN));
        assertThat(availability.read("$.roomCode", String.class)).isEqualTo(MAIN);
        assertThat(availability.read("$.startTime", String.class)).isEqualTo(ten.toString());
        assertThat(availability.read("$.endTime", String.class)).isEqualTo(noon.toString());
        Map<String, Object> m3 = availability.read("$.availableSeats[0]");
        assertThat(m3).isEqualTo(Map.of("id", (int) seat("M3"), "label", "M3", "hasPowerOutlet", true, "nearWindow", false));
    }

    @Test
    void checkedInReservationsBlockAndHistoryDoesNot() {
        TestUser other = testUsers.student();
        // Under way since 07:00 (the clock reads 07:30): checked in on M1; on the others, history.
        fixture.insertReservation(other.id(), seat("M1"), fixture.at(0, "07:00"), fixture.at(0, "09:00"), "CHECKED_IN");
        fixture.insertReservation(testUsers.student().id(), seat("M2"), fixture.at(0, "07:00"), fixture.at(0, "09:00"),
                "NO_SHOW");
        fixture.insertReservation(testUsers.student().id(), seat("M3"), fixture.at(0, "07:00"), fixture.at(0, "09:00"),
                "CANCELLED");

        DocumentContext availability = api.availability(student, catalog.room(MAIN), fixture.at(0, "08:00"),
                fixture.at(0, "09:00")).expect(200);

        assertThat(availability.read("$.availableSeats[*].label", List.class))
                .containsExactly("M2", "M3", "M4", "M5", "M6", "M7", "M8");
    }

    @Test
    void retiredSeatsNeverAppearAndARoomWithoutActiveSeatsHasNoneFree() {
        DocumentContext main = api.availability(student, catalog.room(MAIN), ten, noon).expect(200);
        DocumentContext empty = api.availability(student, catalog.room(EMPTY), ten, noon).expect(200);

        assertThat(main.read("$.availableSeats[*].label", List.class)).doesNotContain("M9").hasSize(8);
        assertThat(empty.read("$.activeSeats", Integer.class)).isZero();
        assertThat(empty.read("$.availableSeats", List.class)).isEmpty();
    }

    @Test
    void anInactiveRoomAndAnUnknownRoomAreBothNotFound() {
        assertThat(api.availability(student, catalog.room(CLOSED), ten, noon).problem(404, "RESOURCE_NOT_FOUND")
                .read("$.detail", String.class)).isEqualTo("Room " + catalog.room(CLOSED) + " was not found.");
        assertThat(api.availability(student, 999_999, ten, noon).problem(404, "RESOURCE_NOT_FOUND")
                .read("$.detail", String.class)).isEqualTo("Room 999999 was not found.");
    }

    @ParameterizedTest(name = "day {0} {1} to day {2} {3}: {4}")
    @CsvSource({
            "1, 12:00, 1, 10:00, INVALID_TIME_RANGE",
            "1, 10:10, 1, 12:00, INVALID_TIME_RANGE",
            "1, 10:00, 1, 14:30, RESERVATION_TOO_LONG",
            "-1, 10:00, -1, 11:00, START_TIME_IN_PAST",
            "8, 10:00, 8, 11:00, BEYOND_BOOKING_HORIZON",
            "1, 07:00, 1, 08:30, OUTSIDE_OPENING_HOURS"})
    void theIntervalMustBeOneThatCouldBeBooked(int startDay, String start, int endDay, String end, String code) {
        api.availability(student, catalog.room(MAIN), fixture.at(startDay, start), fixture.at(endDay, end)).problem(400, code);
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '|', value = {
            "no end|startTime={start}",
            "no offset|startTime={tomorrow}T10:00:00&endTime={end}",
            "not a time|startTime=soon&endTime={end}"})
    void missingAndMalformedTimesAreInvalidParameters(String what, String query) {
        String resolved = query.replace("{tomorrow}", fixture.today().plusDays(1).toString())
                .replace("{start}", BookingApi.encode(fixture.iso(ten)))
                .replace("{end}", BookingApi.encode(fixture.iso(noon)));

        api.client().get("/api/v1/rooms/" + catalog.room(MAIN) + "/availability?" + resolved, api.token(student))
                .problem(400, "INVALID_PARAMETER");
    }

    /** Timestamps the parameters accept, whose local date in the library's zone no calendar holds: a 400, never a 500. */
    @ParameterizedTest(name = "{0} to {1}")
    @CsvSource(delimiter = '|', value = {
            "-999999999-01-01T00:00:00Z|-999999999-01-01T00:30:00Z",
            "+999999999-12-31T23:00:00-17:00|+999999999-12-31T23:30:00-17:00"})
    void aTimestampBeyondTheCalendarsRangeIsAnInvalidTimeNotAServerError(String startTime, String endTime) {
        api.client().get("/api/v1/rooms/" + catalog.room(MAIN) + "/availability?startTime=" + BookingApi.encode(startTime)
                + "&endTime=" + BookingApi.encode(endTime), api.token(student)).problem(400, "INVALID_TIME_RANGE");
    }

    @Test
    void availabilityIsOnlyInformationalTheBookingDecides() {
        DocumentContext before = api.availability(student, catalog.room(MAIN), ten, noon).expect(200);
        assertThat(before.read("$.availableSeats[*].label", List.class)).contains("M1");

        // Someone else books M1 between the student's look and the student's booking.
        api.booked(testUsers.student(), seat("M1"), ten, noon);

        Reply booking = api.book(student, seat("M1"), ten, noon);
        booking.problem(409, "SEAT_ALREADY_RESERVED");
        assertThat(api.availability(student, catalog.room(MAIN), ten, noon).expect(200)
                .read("$.availableSeats[*].label", List.class)).doesNotContain("M1");
    }

    @Test
    void anAvailabilityQueryIsThreeStatementsHoweverManySeatsAndReservations() {
        for (String label : List.of("M1", "M2", "M3", "M4", "M5")) {
            api.booked(testUsers.student(), seat(label), ten, noon);
        }

        List<String> statements = SqlStatementRecorder.record(() -> service.findAvailableSeats(catalog.room(MAIN), ten, noon));

        assertThat(statements).hasSize(3);
        assertThat(statements.get(0)).as("the room").contains("from room ").contains("active");
        assertThat(statements.get(1)).as("its active seats").contains("from seat ").contains("active");
        assertThat(statements.get(2)).as("the ids of the taken seats, from the GiST index")
                .startsWith("SELECT DISTINCT seat_id FROM reservation")
                .contains("tstzrange(start_time, end_time, '[)') && tstzrange(");
    }

    private long seat(String label) {
        return catalog.seat(MAIN, label);
    }
}

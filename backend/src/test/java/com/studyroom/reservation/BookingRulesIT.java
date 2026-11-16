package com.studyroom.reservation;

import static com.studyroom.support.BookingFixture.CLOSED;
import static com.studyroom.support.BookingFixture.MAIN;
import static com.studyroom.support.BookingFixture.NIGHT;
import static org.assertj.core.api.Assertions.assertThat;

import com.jayway.jsonpath.DocumentContext;
import com.studyroom.security.TokenService;
import com.studyroom.support.ApiClient.Reply;
import com.studyroom.support.BookingApi;
import com.studyroom.support.BookingApiTest;
import com.studyroom.support.BookingFixture;
import com.studyroom.support.BookingFixture.Catalog;
import com.studyroom.user.TestUsers;
import com.studyroom.user.TestUsers.TestUser;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * The booking rules over real HTTP, against PostgreSQL: a valid booking, every rule a booking can
 * break with its boundary on both sides, inactive and unknown seats, the quota, and conflicts with
 * existing reservations, which PostgreSQL's exclusion constraints decide. Every refused booking
 * leaves the database exactly as it was.
 *
 * <p>Times are built from the test clock, which {@link BookingFixture#reset()} sets to
 * {@code TestClockConfiguration.START}, and the configured library time zone; no date is fixed.
 * Daylight-saving behavior has its own class, {@link BookingTimeZoneIT}.
 */
@BookingApiTest
class BookingRulesIT {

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
    private TestUser student;

    @BeforeEach
    void startFromTheCatalog() {
        catalog = fixture.reset();
        api = new BookingApi(port, tokens, fixture);
        student = testUsers.student();
    }

    // ---- A valid booking ----

    @Test
    void aValidBookingIsConfirmedForTheCallerAndAnsweredWith201() {
        long seat = seat("M1");
        Instant start = fixture.at(1, "10:00");
        Instant end = fixture.at(1, "12:00");

        Reply reply = api.book(student, seat, start, end);

        DocumentContext body = reply.expect(201);
        long id = body.read("$.id", Long.class);
        assertThat(reply.headers().firstValue("Location")).hasValue("http://localhost:" + port + "/api/v1/reservations/" + id);
        Map<String, Object> json = reply.object();
        assertThat(json).containsOnlyKeys("id", "status", "startTime", "endTime", "room", "seat", "createdAt",
                "checkedInAt", "cancelledAt", "cancelledBy", "cancellationReason", "version");
        assertThat(json).containsEntry("status", "CONFIRMED")
                .containsEntry("version", 0)
                .containsEntry("startTime", start.toString())
                .containsEntry("endTime", end.toString())
                .containsEntry("room", Map.of("id", (int) catalog.room(MAIN), "code", MAIN, "name", "Room " + MAIN, "floor", 1))
                .containsEntry("seat", Map.of("id", (int) seat, "label", "M1"))
                .containsEntry("createdAt", fixture.clock().instant().truncatedTo(ChronoUnit.MICROS).toString());
        assertThat(json).extractingByKeys("checkedInAt", "cancelledAt", "cancelledBy", "cancellationReason").containsOnlyNulls();
        assertThat(fixture.row(id)).containsEntry("user_id", student.id()).containsEntry("seat_id", seat)
                .containsEntry("status", "CONFIRMED").containsEntry("version", 0L);
        assertThat(instant(fixture.row(id).get("start_time"))).isEqualTo(start);
        assertThat(instant(fixture.row(id).get("end_time"))).isEqualTo(end);
        assertThat(api.get(student, BookingApi.RESERVATIONS + "/" + id).object()).isEqualTo(json);
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"userId", "status", "id", "version", "createdAt"})
    void theBodyCanNameNothingButTheSeatAndTheTimes(String member) {
        TestUser other = testUsers.student();
        Object value = member.equals("status") ? "CHECKED_IN" : member.equals("createdAt") ? "2026-01-01T00:00:00Z" : other.id();

        Reply reply = api.client().post(BookingApi.RESERVATIONS, api.token(student), Map.of("seatId", seat("M1"),
                "startTime", fixture.iso(fixture.at(1, "10:00")), "endTime", fixture.iso(fixture.at(1, "11:00")), member, value));

        assertThat(reply.problem(400, "MALFORMED_REQUEST").read("$.detail", String.class))
                .isEqualTo("Field '" + member + "' isn't recognized.");
        assertThat(fixture.reservationCount()).isZero();
    }

    // ---- The interval itself ----

    @ParameterizedTest(name = "{0} to {1}: {2}")
    @CsvSource(delimiter = '|', value = {
            "10:00|10:00|endTime must be after startTime.",
            "11:00|10:00|endTime must be after startTime.",
            "10:15|11:00|on the 30-minute grid",
            "10:00|10:45|on the 30-minute grid",
            "10:00:30|11:00|on the 30-minute grid",
            "10:00:00.5|11:00|on the 30-minute grid",
            "10:00|11:00:00.000001|on the 30-minute grid"})
    void anIntervalOffTheGridOrBackwardsIsRefused(String startTime, String endTime, String detail) {
        Reply reply = bookRaw(seat("M1"), local(1, startTime), local(1, endTime));

        assertThat(reply.problem(400, "INVALID_TIME_RANGE").read("$.detail", String.class)).contains(detail);
        assertThat(fixture.reservationCount()).isZero();
    }

    @Test
    void theGridMessageNamesTheGridAndTheLibrarysTimeZone() {
        Reply reply = bookRaw(seat("M1"), local(1, "10:10"), local(1, "11:00"));

        assertThat(reply.problem(400, "INVALID_TIME_RANGE").read("$.detail", String.class)).isEqualTo(
                "startTime and endTime must be on the 30-minute grid of the library's time zone (" + fixture.zone().getId()
                        + "), such as 10:00 or 10:30, without seconds.");
    }

    /** {@code {tomorrow}} stands for tomorrow's date in the library's zone. */
    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '|', value = {
            "no offset|{tomorrow}T10:00:00",
            "a date only|{tomorrow}",
            "not a time|ten o'clock",
            "a number|1763661600"})
    void aStartTimeThatIsNotATimestampWithAnOffsetIsMalformed(String what, String startTime) {
        String value = startTime.replace("{tomorrow}", fixture.today().plusDays(1).toString());
        Object json = value.chars().allMatch(Character::isDigit) ? Long.valueOf(value) : value;

        Reply reply = api.client().post(BookingApi.RESERVATIONS, api.token(student),
                Map.of("seatId", seat("M1"), "startTime", json, "endTime", local(1, "11:00")));

        assertThat(reply.problem(400, "MALFORMED_REQUEST").read("$.detail", String.class))
                .isEqualTo("Field 'startTime' must be an ISO-8601 timestamp.");
        assertThat(fixture.reservationCount()).isZero();
    }

    /** Timestamps the body accepts, whose local date in the library's zone no calendar holds: a 400, never a 500. */
    @ParameterizedTest(name = "{0} to {1}")
    @CsvSource(delimiter = '|', value = {
            "-999999999-01-01T00:00:00Z|-999999999-01-01T00:30:00Z",
            "+999999999-12-31T23:00:00-17:00|+999999999-12-31T23:30:00-17:00"})
    void aTimestampBeyondTheCalendarsRangeIsAnInvalidTimeNotAServerError(String startTime, String endTime) {
        Reply reply = api.client().post(BookingApi.RESERVATIONS, api.token(student),
                Map.of("seatId", seat("M1"), "startTime", startTime, "endTime", endTime));

        assertThat(reply.problem(400, "INVALID_TIME_RANGE").read("$.detail", String.class)).contains("on the 30-minute grid");
        assertThat(fixture.reservationCount()).isZero();
    }

    @Test
    void missingMembersAreReportedTogether() {
        Reply reply = api.client().post(BookingApi.RESERVATIONS, api.token(student), "{}");

        DocumentContext problem = reply.problem(400, "VALIDATION_FAILED");
        assertThat(problem.read("$.fieldErrors[*].field", List.class)).containsExactly("endTime", "seatId", "startTime");
        assertThat(problem.read("$.fieldErrors[*].message", List.class)).containsOnly("must not be null");
    }

    @Test
    void theSameInstantWrittenWithAnyOffsetIsTheSameBooking() {
        ZonedDateTime start = fixture.at(1, "10:00").atZone(fixture.zone());
        String inUtc = DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(start.toOffsetDateTime().withOffsetSameInstant(ZoneOffset.UTC));
        String inIndia = DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(
                start.toOffsetDateTime().withOffsetSameInstant(ZoneOffset.ofHoursMinutes(5, 30)));
        String endInUtc = DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(
                start.plusHours(1).toOffsetDateTime().withOffsetSameInstant(ZoneOffset.UTC));

        DocumentContext booked = bookRaw(seat("M1"), inUtc, endInUtc).expect(201);
        Reply again = api.client().post(BookingApi.RESERVATIONS, api.token(testUsers.student()), Map.of("seatId", seat("M1"),
                "startTime", inIndia, "endTime", endInUtc));

        assertThat(booked.read("$.startTime", String.class)).isEqualTo(start.toInstant().toString());
        assertThat(inIndia).endsWith("+05:30");
        again.problem(409, "SEAT_ALREADY_RESERVED");
    }

    // ---- Duration ----

    @Test
    void aReservationMayLastFromOneSlotToExactlyTheMaximum() {
        api.book(student, seat("M1"), fixture.at(1, "10:00"), fixture.at(1, "10:30")).expect(201);
        api.book(student, seat("M2"), fixture.at(2, "10:00"), fixture.at(2, "14:00")).expect(201);

        Reply tooLong = api.book(student, seat("M3"), fixture.at(3, "10:00"), fixture.at(3, "14:30"));

        assertThat(tooLong.problem(400, "RESERVATION_TOO_LONG").read("$.detail", String.class))
                .isEqualTo("A reservation may last at most 4 hours.");
        assertThat(fixture.reservationCount()).isEqualTo(2);
    }

    // ---- Not in the past, not too far ahead ----

    @Test
    void aStartBeforeNowIsRefusedEvenByAFractionOfASecond() {
        // The clock reads 07:30:00.123456 local time today: the 07:30 slot began a moment ago.
        assertThat(fixture.clock().instant()).isAfter(fixture.at(0, "07:30"));

        api.book(student, seat("N1"), fixture.at(0, "07:30"), fixture.at(0, "08:00")).problem(400, "START_TIME_IN_PAST");
        api.book(student, seat("N1"), fixture.at(-1, "10:00"), fixture.at(-1, "11:00")).problem(400, "START_TIME_IN_PAST");
        api.book(student, seat("N1"), fixture.at(0, "08:00"), fixture.at(0, "08:30")).expect(201);
    }

    @Test
    void aReservationMayStartAtTheVeryInstantItIsMade() {
        fixture.clock().setInstant(fixture.at(0, "09:00"));

        api.book(student, seat("M1"), fixture.at(0, "09:00"), fixture.at(0, "10:00")).expect(201);
    }

    @Test
    void theHorizonEndsAtTheSameLocalTimeSevenDaysLaterInclusive() {
        fixture.clock().setInstant(fixture.at(0, "09:00"));

        api.book(student, seat("M1"), fixture.at(7, "09:00"), fixture.at(7, "10:00")).expect(201);
        Reply beyond = api.book(student, seat("M2"), fixture.at(7, "09:30"), fixture.at(7, "10:30"));

        assertThat(beyond.problem(400, "BEYOND_BOOKING_HORIZON").read("$.detail", String.class)).isEqualTo(
                "A reservation may start at most 7 days ahead: right now, no later than " + fixture.today().plusDays(7)
                        + " 09:00 (" + fixture.zone().getId() + ").");
    }

    // ---- Opening hours ----

    @Test
    void aReservationMayFillTheOpeningHoursFromOpeningToClosing() {
        api.book(student, seat("M1"), fixture.at(1, "08:00"), fixture.at(1, "09:00")).expect(201);
        api.book(student, seat("M1"), fixture.at(1, "21:00"), fixture.at(1, "22:00")).expect(201);
    }

    @ParameterizedTest(name = "{0} to {1}")
    @CsvSource({"07:30, 08:30", "07:00, 07:30", "21:30, 22:30", "22:00, 22:30"})
    void aReservationOutsideTheOpeningHoursIsRefused(String start, String end) {
        Reply reply = api.book(student, seat("M1"), fixture.at(1, start), fixture.at(1, end));

        assertThat(reply.problem(400, "OUTSIDE_OPENING_HOURS").read("$.detail", String.class)).isEqualTo("The room is open "
                + "from 08:00 to 22:00 (" + fixture.zone().getId() + "), and a reservation must lie within the opening hours "
                + "of a single day.");
    }

    @Test
    void aReservationCannotCrossMidnightEvenInARoomOpenAllEvening() {
        api.book(student, seat("N1"), fixture.at(1, "23:00"), fixture.at(1, "23:30")).expect(201);

        api.book(student, seat("N2"), fixture.at(1, "23:30"), fixture.at(2, "00:30")).problem(400, "OUTSIDE_OPENING_HOURS");
    }

    // ---- The seat and the room ----

    @Test
    void aRetiredSeatASeatOfAnInactiveRoomAndAnUnknownSeatAreAllNotFound() {
        Instant start = fixture.at(1, "10:00");
        Instant end = fixture.at(1, "11:00");
        long retired = seat("M9");
        long inClosedRoom = catalog.seat(CLOSED, "C1");

        for (long seatId : List.of(retired, inClosedRoom, 999_999L)) {
            Reply reply = api.book(student, seatId, start, end);
            assertThat(reply.problem(404, "RESOURCE_NOT_FOUND").read("$.detail", String.class))
                    .isEqualTo("Seat " + seatId + " was not found.");
        }
        assertThat(fixture.reservationCount()).isZero();
    }

    @ParameterizedTest
    @ValueSource(ints = {0, -1})
    void aSeatIdMustBePositive(int seatId) {
        Reply reply = api.book(student, seatId, fixture.at(1, "10:00"), fixture.at(1, "11:00"));

        assertThat(reply.problem(400, "VALIDATION_FAILED").read("$.fieldErrors[0].field", String.class)).isEqualTo("seatId");
    }

    // ---- The quota ----

    @Test
    void aStudentMayHoldThreeReservationsThatHaveNotEndedAndNoMore() {
        api.booked(student, seat("M1"), fixture.at(1, "10:00"), fixture.at(1, "11:00"));
        api.booked(student, seat("M2"), fixture.at(2, "10:00"), fixture.at(2, "11:00"));
        api.booked(student, seat("M3"), fixture.at(3, "10:00"), fixture.at(3, "11:00"));

        Reply fourth = api.book(student, seat("M4"), fixture.at(4, "10:00"), fixture.at(4, "11:00"));

        assertThat(fourth.problem(409, "RESERVATION_LIMIT_REACHED").read("$.detail", String.class)).isEqualTo(
                "You already have 3 upcoming reservations, the most allowed at a time. Cancel one, or book again once one has ended.");
        assertThat(fixture.reservationCount()).isEqualTo(3);
        // The quota is the student's own: another student books the same time freely.
        api.book(testUsers.student(), seat("M4"), fixture.at(4, "10:00"), fixture.at(4, "11:00")).expect(201);
    }

    @Test
    void endedCancelledCompletedAndNoShowReservationsDoNotCountTowardsTheQuota() {
        // Ended but still CONFIRMED (the lifecycle job hasn't settled it), and the three final statuses.
        fixture.insertReservation(student.id(), seat("M1"), fixture.at(-1, "10:00"), fixture.at(-1, "11:00"), "CONFIRMED");
        fixture.insertReservation(student.id(), seat("M2"), fixture.at(1, "10:00"), fixture.at(1, "11:00"), "CANCELLED");
        fixture.insertReservation(student.id(), seat("M3"), fixture.at(-2, "10:00"), fixture.at(-2, "11:00"), "COMPLETED");
        fixture.insertReservation(student.id(), seat("M4"), fixture.at(-3, "10:00"), fixture.at(-3, "11:00"), "NO_SHOW");

        api.booked(student, seat("M1"), fixture.at(1, "12:00"), fixture.at(1, "13:00"));
        api.booked(student, seat("M2"), fixture.at(2, "12:00"), fixture.at(2, "13:00"));
        api.booked(student, seat("M3"), fixture.at(3, "12:00"), fixture.at(3, "13:00"));
        api.book(student, seat("M4"), fixture.at(4, "12:00"), fixture.at(4, "13:00")).problem(409, "RESERVATION_LIMIT_REACHED");
    }

    @Test
    void aReservationUnderWayCountsUntilItEnds() {
        // Checked in from 07:00 to 09:00 today; the clock reads 07:30.
        fixture.insertReservation(student.id(), seat("N1"), fixture.at(0, "07:00"), fixture.at(0, "09:00"), "CHECKED_IN");
        api.booked(student, seat("M1"), fixture.at(1, "10:00"), fixture.at(1, "11:00"));
        api.booked(student, seat("M2"), fixture.at(2, "10:00"), fixture.at(2, "11:00"));

        api.book(student, seat("M3"), fixture.at(3, "10:00"), fixture.at(3, "11:00")).problem(409, "RESERVATION_LIMIT_REACHED");

        // At 09:00 it has ended (its end is excluded), and no longer counts.
        fixture.clock().setInstant(fixture.at(0, "09:00"));
        api.book(student, seat("M3"), fixture.at(3, "10:00"), fixture.at(3, "11:00")).expect(201);
    }

    // ---- Conflicts: decided by PostgreSQL ----

    @ParameterizedTest(name = "{0} to {1}")
    @CsvSource({"10:00, 12:00", "11:00, 13:00", "09:00, 10:30", "10:30, 11:00", "09:00, 13:00", "11:30, 12:00"})
    void aSeatTakenForAnyPartOfTheTimeIsRefusedWith409(String start, String end) {
        api.booked(testUsers.student(), seat("M1"), fixture.at(1, "10:00"), fixture.at(1, "12:00"));

        Reply reply = api.book(student, seat("M1"), fixture.at(1, start), fixture.at(1, end));

        assertThat(reply.problem(409, "SEAT_ALREADY_RESERVED").read("$.detail", String.class))
                .isEqualTo("The seat is already reserved for an overlapping time.");
        assertThat(fixture.reservationCount()).isEqualTo(1);
    }

    @Test
    void aStudentCannotHoldTwoOverlappingReservationsOnAnySeats() {
        api.booked(student, seat("M1"), fixture.at(1, "10:00"), fixture.at(1, "12:00"));

        Reply reply = api.book(student, seat("M2"), fixture.at(1, "11:00"), fixture.at(1, "13:00"));

        assertThat(reply.problem(409, "OVERLAPPING_RESERVATION").read("$.detail", String.class))
                .isEqualTo("You already have a reservation for an overlapping time.");
        // The same seat at the same time breaks both rules; the seat's is reported.
        api.book(student, seat("M1"), fixture.at(1, "10:00"), fixture.at(1, "12:00")).problem(409, "SEAT_ALREADY_RESERVED");
        assertThat(fixture.reservationCount()).isEqualTo(1);
    }

    @Test
    void backToBackReservationsShareNoInstantAndBothSucceed() {
        TestUser other = testUsers.student();
        api.booked(student, seat("M1"), fixture.at(1, "10:00"), fixture.at(1, "12:00"));

        api.book(other, seat("M1"), fixture.at(1, "12:00"), fixture.at(1, "13:00")).expect(201);
        api.book(other, seat("M1"), fixture.at(1, "09:00"), fixture.at(1, "10:00")).expect(201);
        api.book(student, seat("M2"), fixture.at(1, "12:00"), fixture.at(1, "12:30")).expect(201);

        assertThat(fixture.activeReservationsOnSeat(seat("M1"))).isEqualTo(3);
    }

    @Test
    void aConflictWithAReservationNoBookingMadeIsStillRefusedByTheDatabase() {
        // Written with plain SQL, as another writer would: nothing in Java knows about it.
        fixture.insertReservation(testUsers.student().id(), seat("M1"), fixture.at(1, "10:00"), fixture.at(1, "12:00"),
                "CHECKED_IN");

        api.book(student, seat("M1"), fixture.at(1, "11:30"), fixture.at(1, "12:30")).problem(409, "SEAT_ALREADY_RESERVED");
    }

    // ---- Refusals leave no trace ----

    @Test
    void aRefusedBookingChangesNothingAndHoldsNoLock() {
        api.booked(testUsers.student(), seat("M1"), fixture.at(1, "10:00"), fixture.at(1, "12:00"));
        String before = snapshot();

        api.book(student, seat("M1"), fixture.at(1, "11:00"), fixture.at(1, "12:00")).problem(409, "SEAT_ALREADY_RESERVED");
        api.book(student, seat("M1"), fixture.at(1, "06:00"), fixture.at(1, "07:00")).problem(400, "OUTSIDE_OPENING_HOURS");
        api.book(student, seat("M9"), fixture.at(1, "13:00"), fixture.at(1, "14:00")).problem(404, "RESOURCE_NOT_FOUND");

        assertThat(snapshot()).isEqualTo(before);
        // No lock outlived its transaction: the same student, seat and room book at once.
        api.book(student, seat("M1"), fixture.at(1, "12:00"), fixture.at(1, "13:00")).expect(201);
    }

    // ---- Helpers ----

    private long seat(String label) {
        return label.startsWith("N") ? catalog.seat(NIGHT, label) : catalog.seat(MAIN, label);
    }

    /** A local wall-clock time in the library's zone, so many days after today, with the offset it has then. */
    private String local(int daysAhead, String time) {
        ZonedDateTime local = fixture.today().plusDays(daysAhead).atTime(LocalTime.parse(time)).atZone(fixture.zone());
        return DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(local.toOffsetDateTime());
    }

    private Reply bookRaw(long seatId, String startTime, String endTime) {
        return api.client().post(BookingApi.RESERVATIONS, api.token(student),
                Map.of("seatId", seatId, "startTime", startTime, "endTime", endTime));
    }

    /**
     * Every reservation, room, seat and account row as text, with its row version ({@code xmin},
     * which only a write changes: a row lock leaves it alone).
     */
    private String snapshot() {
        return String.join("\n", jdbc.queryForList("""
                SELECT 'reservation ' || r::text FROM reservation r
                UNION ALL SELECT 'room ' || m::text || ' xmin=' || m.xmin FROM room m
                UNION ALL SELECT 'seat ' || s::text || ' xmin=' || s.xmin FROM seat s
                UNION ALL SELECT 'app_user ' || u.id || ' xmin=' || u.xmin FROM app_user u
                ORDER BY 1
                """, String.class));
    }

    private static Instant instant(Object timestamp) {
        return timestamp instanceof java.sql.Timestamp sql ? sql.toInstant() : (Instant) timestamp;
    }
}

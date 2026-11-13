package com.studyroom.reservation;

import static com.studyroom.support.BookingApi.RESERVATIONS;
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
import java.time.Duration;
import java.time.Instant;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;

/**
 * Check-in over real HTTP: what's recorded and what's kept, the window on both sides of both of its
 * boundaries to the microsecond, the end, every status that can't be checked in to, other students'
 * reservations, a disabled account, and the window in elapsed time on the night the clocks go forward.
 * The default settings: the window runs from 15 minutes before the start to 15 minutes after it.
 */
@BookingApiTest
class CheckInIT {

    private static final DateTimeFormatter LOCAL = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm xxx", Locale.ROOT);

    @LocalServerPort
    private int port;

    @Autowired
    private BookingFixture fixture;

    @Autowired
    private TestUsers testUsers;

    @Autowired
    private TokenService tokens;

    @Autowired
    private ReservationLifecycle lifecycle;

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

    // ---- A check-in ----

    @Test
    void theOwnerChecksInAndOnlyTheStatusTheCheckInTimeTheUpdateTimeAndTheVersionChange() {
        long id = api.booked(student, seat("M1"), ten, noon);
        Map<String, Object> booked = fixture.row(id);
        fixture.clock().setInstant(ten.minus(Duration.ofMinutes(7)).plusNanos(250_123_456));
        Instant now = fixture.clock().instant().truncatedTo(ChronoUnit.MICROS);

        DocumentContext checkedIn = api.checkIn(student, id).expect(200);

        assertThat(checkedIn.read("$.id", Long.class)).isEqualTo(id);
        assertThat(checkedIn.read("$.status", String.class)).isEqualTo("CHECKED_IN");
        assertThat(checkedIn.read("$.checkedInAt", String.class)).isEqualTo(now.toString());
        assertThat(checkedIn.read("$.version", Long.class)).isEqualTo(1L);
        assertThat(checkedIn.read("$.startTime", String.class)).isEqualTo(ten.toString());
        assertThat(checkedIn.read("$.endTime", String.class)).isEqualTo(noon.toString());
        assertThat(checkedIn.read("$.seat.label", String.class)).isEqualTo("M1");
        assertThat(checkedIn.read("$.room.code", String.class)).isEqualTo(MAIN);
        Map<String, Object> row = fixture.row(id);
        assertThat(row).containsEntry("status", "CHECKED_IN").containsEntry("version", 1L)
                .containsEntry("user_id", student.id()).containsEntry("seat_id", seat("M1"))
                .containsEntry("start_time", booked.get("start_time")).containsEntry("end_time", booked.get("end_time"))
                .containsEntry("created_at", booked.get("created_at"))
                .containsEntry("cancelled_at", null).containsEntry("cancelled_by", null).containsEntry("cancellation_reason", null);
        assertThat(BookingFixture.instant(row.get("checked_in_at"))).isEqualTo(now);
        assertThat(BookingFixture.instant(row.get("updated_at"))).isEqualTo(now);
        // Committed: the owner reads exactly that back.
        assertThat(api.get(student, RESERVATIONS + "/" + id).object()).isEqualTo(checkedIn.read("$"));
    }

    @Test
    void aCheckedInReservationKeepsItsSeatAndItsOwnersTimeUntilItEnds() {
        long id = api.booked(student, seat("M1"), ten, noon);
        Instant eleven = fixture.at(1, "11:00");
        Instant elevenThirty = fixture.at(1, "11:30");
        Instant one = fixture.at(1, "13:00");
        fixture.clock().setInstant(ten);
        api.checkIn(student, id).expect(200);

        fixture.clock().setInstant(eleven);
        api.book(testUsers.student(), seat("M1"), elevenThirty, noon).problem(409, "SEAT_ALREADY_RESERVED");
        api.book(student, seat("M2"), elevenThirty, noon).problem(409, "OVERLAPPING_RESERVATION");
        assertThat(api.availability(student, catalog.room(MAIN), elevenThirty, noon).expect(200)
                .read("$.availableSeats[*].label", List.class)).doesNotContain("M1");
        // From its end, both are free: the interval excludes it.
        api.book(testUsers.student(), seat("M1"), noon, one).expect(201);
        api.book(student, seat("M2"), noon, one).expect(201);
    }

    // ---- The window ----

    @Test
    void checkInOpensFifteenMinutesBeforeTheStartAndNotAMicrosecondEarlier() {
        long id = api.booked(student, seat("M1"), ten, noon);
        Map<String, Object> before = fixture.row(id);
        Instant opens = ten.minus(Duration.ofMinutes(15));

        fixture.clock().setInstant(opens.minusNanos(1_000));
        Reply early = api.checkIn(student, id);

        assertThat(early.problem(409, "CHECK_IN_TOO_EARLY").read("$.detail", String.class))
                .isEqualTo("Check-in opens at " + local(opens) + ", 15 minutes before the reservation starts.");
        assertThat(fixture.row(id)).isEqualTo(before);

        fixture.clock().setInstant(opens);
        assertThat(api.checkIn(student, id).expect(200).read("$.checkedInAt", String.class)).isEqualTo(opens.toString());
    }

    @Test
    void checkInClosesFifteenMinutesAfterTheStartAndNotAMicrosecondLater() {
        TestUser other = testUsers.student();
        long onTime = api.booked(student, seat("M1"), ten, noon);
        long late = api.booked(other, seat("M2"), ten, noon);
        Map<String, Object> lateBefore = fixture.row(late);
        Instant closes = ten.plus(Duration.ofMinutes(15));

        fixture.clock().setInstant(closes);
        assertThat(api.checkIn(student, onTime).expect(200).read("$.checkedInAt", String.class)).isEqualTo(closes.toString());

        fixture.clock().setInstant(closes.plusNanos(1_000));
        Reply tooLate = api.checkIn(other, late);

        assertThat(tooLate.problem(409, "CHECK_IN_TOO_LATE").read("$.detail", String.class))
                .isEqualTo("Check-in closed at " + local(closes) + ", 15 minutes after the reservation started.");
        assertThat(fixture.row(late)).isEqualTo(lateBefore);
    }

    @Test
    void aReservationThatHasEndedCanNoLongerBeCheckedInTo() {
        long id = api.booked(student, seat("M1"), ten, noon);
        Map<String, Object> before = fixture.row(id);

        for (Instant after : List.of(noon, noon.plusNanos(1_000), noon.plus(Duration.ofDays(2)))) {
            fixture.clock().setInstant(after);
            assertThat(api.checkIn(student, id).problem(409, "CHECK_IN_TOO_LATE").read("$.detail", String.class))
                    .as("at %s", after)
                    .isEqualTo("The reservation ended at " + local(noon) + ", so it can no longer be checked in to.");
        }
        assertThat(fixture.row(id)).isEqualTo(before);
    }

    @Test
    void theOwnersCancellationClosesExactlyAsCheckInOpensSoTheyNeverOverlap() {
        // With the defaults, the cancellation cutoff and the opening of check-in are both 15 minutes
        // before the start: the owner can't race a cancellation of their own against a check-in.
        long first = api.booked(student, seat("M1"), ten, noon);
        TestUser other = testUsers.student();
        long second = api.booked(other, seat("M2"), ten, noon);
        Instant opens = ten.minus(Duration.ofMinutes(15));

        fixture.clock().setInstant(opens.minusNanos(1_000));
        api.checkIn(student, first).problem(409, "CHECK_IN_TOO_EARLY");
        api.cancel(student, first).expect(200);

        fixture.clock().setInstant(opens);
        api.cancel(other, second).problem(409, "CANCELLATION_DEADLINE_PASSED");
        api.checkIn(other, second).expect(200);
    }

    @Test
    void theWindowIsElapsedTimeOnTheNightTheClocksGoForward() {
        // Sunday 14 March 2027: at 02:00 PST the clocks jump to 03:00 PDT. A reservation at 03:00 PDT
        // (10:00 UTC) opens for check-in fifteen minutes earlier in elapsed time: 01:45 PST, 09:45 UTC.
        fixture.clock().setInstant(Instant.parse("2027-03-13T12:00:00Z"));
        Instant three = Instant.parse("2027-03-14T10:00:00Z");
        Instant four = Instant.parse("2027-03-14T11:00:00Z");
        assertThat(three.atZone(fixture.zone()).toLocalTime()).isEqualTo(LocalTime.of(3, 0));
        long first = api.booked(student, catalog.seat(NIGHT, "N1"), three, four);
        TestUser other = testUsers.student();
        long second = api.booked(other, catalog.seat(NIGHT, "N2"), three, four);

        fixture.clock().setInstant(Instant.parse("2027-03-14T09:44:59.999999Z"));
        assertThat(api.checkIn(other, second).problem(409, "CHECK_IN_TOO_EARLY").read("$.detail", String.class))
                .isEqualTo("Check-in opens at 2027-03-14 01:45 -08:00 (America/Los_Angeles), 15 minutes before the "
                        + "reservation starts.");

        fixture.clock().setInstant(Instant.parse("2027-03-14T09:45:00Z"));
        assertThat(api.checkIn(student, first).expect(200).read("$.checkedInAt", String.class)).isEqualTo("2027-03-14T09:45:00Z");
    }

    // ---- Statuses ----

    @Test
    void aSecondCheckInIsRefusedAndChangesNothing() {
        long id = api.booked(student, seat("M1"), ten, noon);
        fixture.clock().setInstant(ten.minus(Duration.ofMinutes(5)));
        api.checkIn(student, id).expect(200);
        Map<String, Object> checkedIn = fixture.row(id);

        fixture.clock().advanceBy(Duration.ofMinutes(3));
        Reply again = api.checkIn(student, id);

        assertThat(again.problem(409, "INVALID_STATUS_TRANSITION").read("$.detail", String.class))
                .isEqualTo("Reservation " + id + " is CHECKED_IN: only a confirmed reservation can be checked in to.");
        assertThat(fixture.row(id)).isEqualTo(checkedIn).containsEntry("version", 1L);
    }

    @Test
    void aCancelledReservationCannotBeCheckedInTo() {
        long id = api.booked(student, seat("M1"), ten, noon);
        api.cancel(student, id).expect(200);
        Map<String, Object> cancelled = fixture.row(id);
        fixture.clock().setInstant(ten);

        assertThat(api.checkIn(student, id).problem(409, "INVALID_STATUS_TRANSITION").read("$.detail", String.class))
                .isEqualTo("Reservation " + id + " is CANCELLED: only a confirmed reservation can be checked in to.");
        assertThat(fixture.row(id)).isEqualTo(cancelled);
    }

    @Test
    void aNoShowCannotBeCheckedInToNotEvenAtAnInstantItsWindowWouldStillHaveAllowed() {
        long id = api.booked(student, seat("M1"), ten, noon);
        Instant closes = ten.plus(Duration.ofMinutes(15));
        // The job ran a microsecond after the window closed, as another instance's clock may say...
        lifecycle.run(closes.plusNanos(1_000));
        Map<String, Object> noShow = fixture.row(id);
        assertThat(noShow).containsEntry("status", "NO_SHOW");

        // ...while this one's still reads the window's last instant: the status decides, not the clock.
        fixture.clock().setInstant(closes);
        assertThat(api.checkIn(student, id).problem(409, "INVALID_STATUS_TRANSITION").read("$.detail", String.class))
                .isEqualTo("Reservation " + id + " is NO_SHOW: only a confirmed reservation can be checked in to.");
        assertThat(fixture.row(id)).isEqualTo(noShow);
    }

    @Test
    void aCompletedReservationCannotBeCheckedInToAgain() {
        long id = api.booked(student, seat("M1"), ten, noon);
        fixture.clock().setInstant(ten);
        api.checkIn(student, id).expect(200);
        lifecycle.run(noon);
        Map<String, Object> completed = fixture.row(id);
        assertThat(completed).containsEntry("status", "COMPLETED");

        api.checkIn(student, id).problem(409, "INVALID_STATUS_TRANSITION");

        assertThat(fixture.row(id)).isEqualTo(completed);
    }

    // ---- Who ----

    @Test
    void anotherStudentsReservationLooksExactlyLikeOneThatDoesNotExist() {
        long id = api.booked(student, seat("M1"), ten, noon);
        Map<String, Object> before = fixture.row(id);
        fixture.clock().setInstant(ten);

        assertThat(api.checkIn(testUsers.student(), id).problem(404, "RESOURCE_NOT_FOUND").read("$.detail", String.class))
                .isEqualTo("Reservation " + id + " was not found.");
        assertThat(api.checkIn(testUsers.student(), 999_999).problem(404, "RESOURCE_NOT_FOUND").read("$.detail", String.class))
                .isEqualTo("Reservation 999999 was not found.");
        // Administrators included: the owner's endpoint is the owner's alone.
        api.checkIn(testUsers.admin(), id).problem(404, "RESOURCE_NOT_FOUND");
        assertThat(fixture.row(id)).isEqualTo(before);
    }

    @Test
    void aDisabledAccountCannotCheckInEvenWithATokenIssuedBeforeAndAnAnonymousRequestMustAuthenticate() {
        long id = api.booked(student, seat("M1"), ten, noon);
        Map<String, Object> before = fixture.row(id);
        fixture.clock().setInstant(ten);
        String token = api.token(student);
        testUsers.disable(student);

        api.client().post(RESERVATIONS + "/" + id + "/check-in", token, null).problem(401, "INVALID_ACCESS_TOKEN");
        api.client().post(RESERVATIONS + "/" + id + "/check-in", null, null).problem(401, "AUTHENTICATION_REQUIRED");

        assertThat(fixture.row(id)).isEqualTo(before);
        testUsers.enable(student);
        api.checkIn(student, id).expect(200);
    }

    // ---- Helpers ----

    private long seat(String label) {
        return catalog.seat(MAIN, label);
    }

    /** As the problem details write it: the library's local time, its offset and its zone. */
    private String local(Instant instant) {
        return instant.atZone(fixture.zone()).format(LOCAL) + " (" + fixture.zone().getId() + ")";
    }
}

package com.studyroom.reservation;

import static com.studyroom.support.BookingFixture.MAIN;
import static com.studyroom.support.BookingFixture.NIGHT;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.jayway.jsonpath.DocumentContext;
import com.studyroom.security.TokenService;
import com.studyroom.support.BookingApi;
import com.studyroom.support.BookingApiTest;
import com.studyroom.support.BookingFixture;
import com.studyroom.support.BookingFixture.Catalog;
import com.studyroom.user.TestUsers;
import com.studyroom.user.TestUsers.TestUser;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.zone.ZoneOffsetTransition;
import java.util.Map;
import java.util.function.Predicate;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Time zones and daylight-saving changes over real HTTP: the library's configured zone decides the
 * local rules, and instants are what's stored and compared.
 *
 * <p>No date is fixed. Each test finds the configured zone's next change after the test clock's
 * start (clocks going back, or forward), and sets the clock a few days before it, as a student
 * booking ahead would be. A zone without daylight saving skips these tests. The test JVMs run in
 * America/New_York, a zone other than the library's, so a rule evaluated in the JVM's zone, or in
 * UTC, would fail here.
 */
@BookingApiTest
class BookingTimeZoneIT {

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

    @Test
    void theLibrarysZoneIsNeitherTheJvmsNorUtc() {
        // A precondition of everything below: otherwise a rule evaluated in the wrong zone could pass.
        assertThat(fixture.zone()).isNotEqualTo(ZoneId.systemDefault());
        assertThat(fixture.zone().getRules().isFixedOffset()).isFalse();
    }

    @Test
    void onTheNightTheClocksGoBackMidnightToFourIsFiveHoursAndTooLong() {
        LocalDate night = setClockDaysBefore(ZoneOffsetTransition::isOverlap, 2);

        Instant midnight = local(night, "00:00");
        api.book(student, seat("N1"), midnight, local(night, "04:00")).problem(400, "RESERVATION_TOO_LONG");
        long id = api.booked(student, seat("N1"), midnight, local(night, "03:00"));

        // 00:00 to 03:00 by the wall clock, and four hours of seat time: the maximum, exactly.
        assertThat(jdbc.queryForObject("SELECT extract(epoch FROM end_time - start_time) FROM reservation WHERE id = ?",
                Double.class, id)).isEqualTo(4 * 3600.0);
    }

    @Test
    void theTwoOneOClocksOfThatNightAreToldApartByTheirOffsets() {
        ZoneOffsetTransition fallBack = nextTransition(ZoneOffsetTransition::isOverlap);
        LocalDate night = setClockDaysBefore(ZoneOffsetTransition::isOverlap, 2);
        LocalTime oneOClock = LocalTime.of(1, 0);
        OffsetDateTime first = OffsetDateTime.of(night, oneOClock, fallBack.getOffsetBefore());
        OffsetDateTime second = OffsetDateTime.of(night, oneOClock, fallBack.getOffsetAfter());

        DocumentContext booked = api.client().post(BookingApi.RESERVATIONS, api.token(student), Map.of("seatId", seat("N2"),
                "startTime", DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(first),
                "endTime", DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(second))).expect(201);

        Instant start = Instant.parse(booked.read("$.startTime", String.class));
        Instant end = Instant.parse(booked.read("$.endTime", String.class));
        assertThat(start).isEqualTo(first.toInstant());
        assertThat(Duration.between(start, end)).isEqualTo(Duration.ofHours(1));
    }

    @Test
    void onTheNightTheClocksGoForwardMidnightToHalfPastFourIsThreeAndAHalfHours() {
        LocalDate night = setClockDaysBefore(ZoneOffsetTransition::isGap, 2);

        // Four and a half hours by the wall clock, longer than the maximum; three and a half elapsed.
        long id = api.booked(student, seat("N1"), local(night, "00:00"), local(night, "04:30"));

        assertThat(jdbc.queryForObject("SELECT extract(epoch FROM end_time - start_time) FROM reservation WHERE id = ?",
                Double.class, id)).isEqualTo(3.5 * 3600);
    }

    @Test
    void theHorizonCountsCalendarDaysAcrossTheChangeNotHours() {
        LocalDate night = nextTransition(ZoneOffsetTransition::isOverlap).getDateTimeBefore().toLocalDate();
        fixture.clock().setInstant(local(night.minusDays(3), "10:00"));
        Instant limit = local(night.plusDays(4), "10:00");

        // Seven calendar days ahead, at the same local time: 169 hours, since the night has 25.
        assertThat(Duration.between(fixture.clock().instant(), limit)).isEqualTo(Duration.ofHours(169));
        api.book(student, seat("M1"), limit, limit.plus(Duration.ofHours(1))).expect(201);
        api.book(testUsers.student(), seat("M2"), limit.plus(Duration.ofMinutes(30)), limit.plus(Duration.ofMinutes(90)))
                .problem(400, "BEYOND_BOOKING_HORIZON");
    }

    @Test
    void openingHoursAreTheLibrarysWallClockOnEitherSideOfTheChange() {
        LocalDate night = setClockDaysBefore(ZoneOffsetTransition::isOverlap, 2);
        // 08:00 to 09:00 the day before the clocks go back: the first hour the room is open.
        Instant dayBefore = local(night.minusDays(1), "08:00");
        Instant sameUtcTimeAfter = dayBefore.plus(Duration.ofDays(1));

        api.book(student, seat("M1"), dayBefore, dayBefore.plus(Duration.ofHours(1))).expect(201);

        // The same UTC hour a day later is 07:00 to 08:00 by the library's clock: before opening.
        assertThat(sameUtcTimeAfter.atZone(fixture.zone()).toLocalTime()).isEqualTo(LocalTime.of(7, 0));
        api.book(student, seat("M1"), sameUtcTimeAfter, sameUtcTimeAfter.plus(Duration.ofHours(1)))
                .problem(400, "OUTSIDE_OPENING_HOURS");
        api.book(student, seat("M1"), local(night, "08:00"), local(night, "09:00")).expect(201);
    }

    // ---- Helpers ----

    /** Sets the clock to noon, local time, so many days before the next such change; returns the change's date. */
    private LocalDate setClockDaysBefore(Predicate<ZoneOffsetTransition> kind, int days) {
        LocalDate date = nextTransition(kind).getDateTimeBefore().toLocalDate();
        fixture.clock().setInstant(local(date.minusDays(days), "12:00"));
        return date;
    }

    /** The configured zone's next change of the kind after the test clock's start; skips the test if there's none. */
    private ZoneOffsetTransition nextTransition(Predicate<ZoneOffsetTransition> kind) {
        ZoneOffsetTransition transition = fixture.zone().getRules().nextTransition(fixture.clock().instant());
        while (transition != null && !kind.test(transition)) {
            transition = fixture.zone().getRules().nextTransition(transition.getInstant());
        }
        assumeTrue(transition != null, "the library's time zone has no daylight-saving changes");
        return transition;
    }

    /** A wall-clock time on a date in the library's zone; the earlier one, should it occur twice. */
    private Instant local(LocalDate date, String time) {
        return date.atTime(LocalTime.parse(time)).atZone(fixture.zone()).toInstant();
    }

    private long seat(String label) {
        return label.startsWith("N") ? catalog.seat(NIGHT, label) : catalog.seat(MAIN, label);
    }
}

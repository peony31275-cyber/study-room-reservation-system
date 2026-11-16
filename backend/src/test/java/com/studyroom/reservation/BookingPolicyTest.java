package com.studyroom.reservation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import com.studyroom.common.error.BusinessRuleViolationException;
import com.studyroom.common.error.ErrorCode;
import com.studyroom.common.error.ResourceConflictException;
import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.Period;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.context.annotation.UserConfigurations;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.ClassPathResource;

/**
 * The booking rules on their own, with a fixed "now": every boundary on both sides, the precedence
 * of the rules, daylight-saving changes, zones whose offset isn't whole hours, and the checks that
 * refuse a configuration that makes no sense. {@code BookingRulesIT} and {@code BookingTimeZoneIT}
 * run the same rules over HTTP.
 *
 * <p>The dates here are fixed on purpose, unlike in the integration tests: the rules are pure
 * functions of the instants and "now" they're given, and the daylight-saving cases need dates on
 * which America/Los_Angeles changes its clocks (1 November and 8 March 2026).
 */
class BookingPolicyTest {

    private static final ZoneId LOS_ANGELES = ZoneId.of("America/Los_Angeles");
    private static final BookingPolicy POLICY = policy(LOS_ANGELES);
    /** Tuesday 10 November 2026, 07:30:00.123456 in Los Angeles (PST, UTC-8). */
    private static final Instant NOW = Instant.parse("2026-11-10T15:30:00.123456Z");

    // ---- The interval ----

    @Test
    void aWellFormedIntervalPasses() {
        assertThatCode(() -> POLICY.checkInterval(la("2026-11-11T10:00"), la("2026-11-11T12:00"), NOW)).doesNotThrowAnyException();
    }

    @ParameterizedTest(name = "{0} to {1}")
    @CsvSource({"2026-11-11T10:00, 2026-11-11T10:00", "2026-11-11T11:00, 2026-11-11T10:00"})
    void anEndThatIsNotAfterTheStartIsRefused(String start, String end) {
        assertRefused(() -> POLICY.checkInterval(la(start), la(end), NOW), ErrorCode.INVALID_TIME_RANGE,
                "endTime must be after startTime.");
    }

    @ParameterizedTest(name = "{0} to {1}")
    @CsvSource({"2026-11-11T10:15, 2026-11-11T11:00", "2026-11-11T10:00, 2026-11-11T10:59", "2026-11-11T10:00:01, 2026-11-11T11:00"})
    void aTimeOffTheGridIsRefused(String start, String end) {
        assertRefused(() -> POLICY.checkInterval(la(start), la(end), NOW), ErrorCode.INVALID_TIME_RANGE,
                "startTime and endTime must be on the 30-minute grid of the library's time zone (America/Los_Angeles), "
                        + "such as 10:00 or 10:30, without seconds.");
    }

    @Test
    void aMicrosecondOffTheGridIsOffTheGrid() {
        Instant start = la("2026-11-11T10:00").plusNanos(1_000);

        assertRefused(() -> POLICY.checkInterval(start, la("2026-11-11T11:00"), NOW), ErrorCode.INVALID_TIME_RANGE, null);
    }

    @Test
    void theGridIsTheLibrarysWallClockNotUtcs() {
        // Kathmandu is UTC+05:45: 10:00 there is 04:15 UTC, on its grid though not on UTC's.
        BookingPolicy kathmandu = policy(ZoneId.of("Asia/Kathmandu"));
        Instant tenThere = Instant.parse("2026-11-11T04:15:00Z");
        Instant tenUtc = Instant.parse("2026-11-11T10:00:00Z");

        assertThatCode(() -> kathmandu.checkInterval(tenThere, tenThere.plus(Duration.ofHours(1)), NOW))
                .doesNotThrowAnyException();
        assertRefused(() -> kathmandu.checkInterval(tenUtc, tenUtc.plus(Duration.ofHours(1)), NOW),
                ErrorCode.INVALID_TIME_RANGE, null);
    }

    @Test
    void aReservationLastsFromOneSlotToExactlyTheMaximum() {
        assertThatCode(() -> POLICY.checkInterval(la("2026-11-11T10:00"), la("2026-11-11T10:30"), NOW)).doesNotThrowAnyException();
        assertThatCode(() -> POLICY.checkInterval(la("2026-11-11T10:00"), la("2026-11-11T14:00"), NOW)).doesNotThrowAnyException();
        assertRefused(() -> POLICY.checkInterval(la("2026-11-11T10:00"), la("2026-11-11T14:30"), NOW),
                ErrorCode.RESERVATION_TOO_LONG, "A reservation may last at most 4 hours.");
    }

    @Test
    void theStartMayBeNowButNotAMomentBefore() {
        Instant onTheGrid = la("2026-11-10T09:00");

        assertThatCode(() -> POLICY.checkInterval(onTheGrid, onTheGrid.plus(Duration.ofHours(1)), onTheGrid))
                .doesNotThrowAnyException();
        assertRefused(() -> POLICY.checkInterval(onTheGrid, onTheGrid.plus(Duration.ofHours(1)), onTheGrid.plusNanos(1_000)),
                ErrorCode.START_TIME_IN_PAST, "startTime has already passed.");
    }

    @Test
    void theHorizonIsTheSameLocalTimeSevenDaysLaterInclusive() {
        Instant now = la("2026-11-10T09:00");

        assertThat(POLICY.latestStart(now)).isEqualTo(la("2026-11-17T09:00"));
        assertThatCode(() -> POLICY.checkInterval(la("2026-11-17T09:00"), la("2026-11-17T10:00"), now)).doesNotThrowAnyException();
        assertRefused(() -> POLICY.checkInterval(la("2026-11-17T09:30"), la("2026-11-17T10:30"), now),
                ErrorCode.BEYOND_BOOKING_HORIZON,
                "A reservation may start at most 7 days ahead: right now, no later than 2026-11-17 09:00 (America/Los_Angeles).");
    }

    @Test
    void theRulesApplyInOrderEndGridDurationPastHorizon() {
        // Off the grid and in the past: the grid is reported.
        assertRefused(() -> POLICY.checkInterval(la("2026-11-09T10:15"), la("2026-11-09T11:00"), NOW), ErrorCode.INVALID_TIME_RANGE, null);
        // Too long and in the past: the duration is reported.
        assertRefused(() -> POLICY.checkInterval(la("2026-11-09T08:00"), la("2026-11-09T13:00"), NOW), ErrorCode.RESERVATION_TOO_LONG, null);
        // Backwards beats everything.
        assertRefused(() -> POLICY.checkInterval(la("2026-11-30T10:15"), la("2026-11-09T10:00"), NOW), ErrorCode.INVALID_TIME_RANGE,
                "endTime must be after startTime.");
    }

    @Test
    void anInstantFarOutsideTimestamptzsRangeIsRefusedBeforeAnythingElse() {
        Instant farAhead = OffsetDateTime.of(LocalDateTime.of(300_000, 1, 1, 10, 0), ZoneOffset.UTC).toInstant();

        assertRefused(() -> POLICY.checkInterval(farAhead, farAhead.plus(Duration.ofHours(1)), NOW),
                ErrorCode.BEYOND_BOOKING_HORIZON, null);
    }

    /**
     * Instants a request can still name (an {@code OffsetDateTime} accepts years up to ±999,999,999), but whose
     * local date in Los Angeles is beyond {@code LocalDate}'s range: converting them threw a
     * {@code DateTimeException}, and the request got a 500. They're off every grid instead.
     */
    @ParameterizedTest(name = "{0} to {1}")
    @CsvSource({
            "-999999999-01-01T00:00:00Z, -999999999-01-01T00:30:00Z",
            "+999999999-12-31T23:00:00-17:00, +999999999-12-31T23:30:00-17:00"})
    void anInstantBeyondTheCalendarsRangeIsOffTheGridNotAnError(String start, String end) {
        assertRefused(() -> POLICY.checkInterval(OffsetDateTime.parse(start).toInstant(), OffsetDateTime.parse(end).toInstant(), NOW),
                ErrorCode.INVALID_TIME_RANGE,
                "startTime and endTime must be on the 30-minute grid of the library's time zone (America/Los_Angeles), "
                        + "such as 10:00 or 10:30, without seconds.");
    }

    // ---- Daylight saving (America/Los_Angeles: back on 1 November 2026, forward on 8 March 2026) ----

    @Test
    void onTheNightTheClocksGoBackDurationIsElapsedTime() {
        Instant now = la("2026-10-30T12:00");
        Instant midnight = la("2026-11-01T00:00");

        // 00:00 to 03:00 by the wall clock is four hours; to 04:00, five.
        assertThatCode(() -> POLICY.checkInterval(midnight, la("2026-11-01T03:00"), now)).doesNotThrowAnyException();
        assertRefused(() -> POLICY.checkInterval(midnight, la("2026-11-01T04:00"), now), ErrorCode.RESERVATION_TOO_LONG, null);
    }

    @Test
    void theRepeatedHourIsOnTheGridUnderEitherOffset() {
        Instant now = la("2026-10-30T12:00");
        Instant firstOneThirty = OffsetDateTime.parse("2026-11-01T01:30-07:00").toInstant();
        Instant secondOneThirty = OffsetDateTime.parse("2026-11-01T01:30-08:00").toInstant();

        assertThat(Duration.between(firstOneThirty, secondOneThirty)).isEqualTo(Duration.ofHours(1));
        assertThatCode(() -> POLICY.checkInterval(firstOneThirty, secondOneThirty, now)).doesNotThrowAnyException();
        assertThatCode(() -> POLICY.checkOpeningHours(firstOneThirty, secondOneThirty, LocalTime.MIDNIGHT, LocalTime.of(23, 30)))
                .doesNotThrowAnyException();
    }

    @Test
    void onTheNightTheClocksGoForwardMidnightToHalfPastFourIsThreeAndAHalfHours() {
        Instant now = la("2026-03-06T12:00");

        assertThat(Duration.between(la("2026-03-08T00:00"), la("2026-03-08T04:30"))).isEqualTo(Duration.ofMinutes(210));
        assertThatCode(() -> POLICY.checkInterval(la("2026-03-08T00:00"), la("2026-03-08T04:30"), now)).doesNotThrowAnyException();
    }

    @Test
    void theHorizonCountsCalendarDaysAcrossEitherChange() {
        assertThat(Duration.between(la("2026-10-29T10:00"), POLICY.latestStart(la("2026-10-29T10:00")))).isEqualTo(Duration.ofHours(169));
        assertThat(Duration.between(la("2026-03-05T10:00"), POLICY.latestStart(la("2026-03-05T10:00")))).isEqualTo(Duration.ofHours(167));
    }

    // ---- Opening hours ----

    @Test
    void anIntervalMayFillTheOpeningHoursExactly() {
        assertThatCode(() -> POLICY.checkOpeningHours(la("2026-11-11T08:00"), la("2026-11-11T22:00"), LocalTime.of(8, 0),
                LocalTime.of(22, 0))).doesNotThrowAnyException();
    }

    @ParameterizedTest(name = "{0} to {1}")
    @CsvSource({"2026-11-11T07:30, 2026-11-11T09:00", "2026-11-11T21:00, 2026-11-11T22:30",
            "2026-11-11T23:00, 2026-11-12T01:00", "2026-11-11T22:00, 2026-11-11T22:30"})
    void anIntervalOutsideTheOpeningHoursOrAcrossMidnightIsRefused(String start, String end) {
        assertRefused(() -> POLICY.checkOpeningHours(la(start), la(end), LocalTime.of(8, 0), LocalTime.of(22, 0)),
                ErrorCode.OUTSIDE_OPENING_HOURS, "The room is open from 08:00 to 22:00 (America/Los_Angeles), and a "
                        + "reservation must lie within the opening hours of a single day.");
    }

    @Test
    void aRoomOpenUntilLateStillCannotBeBookedPastMidnight() {
        assertRefused(() -> POLICY.checkOpeningHours(la("2026-11-11T23:30"), la("2026-11-12T00:00"), LocalTime.MIDNIGHT,
                LocalTime.of(23, 59)), ErrorCode.OUTSIDE_OPENING_HOURS, null);
    }

    @Test
    void openingHoursAreTheLibrarysWallClockOnTheDayTheClocksGoBack() {
        // 15:00 UTC is 08:00 the day before the change (PDT), and 07:00 on the day itself (PST).
        LocalTime eight = LocalTime.of(8, 0);
        LocalTime ten = LocalTime.of(22, 0);

        assertThatCode(() -> POLICY.checkOpeningHours(Instant.parse("2026-10-31T15:00:00Z"), Instant.parse("2026-10-31T16:00:00Z"),
                eight, ten)).doesNotThrowAnyException();
        assertRefused(() -> POLICY.checkOpeningHours(Instant.parse("2026-11-01T15:00:00Z"), Instant.parse("2026-11-01T16:00:00Z"),
                eight, ten), ErrorCode.OUTSIDE_OPENING_HOURS, null);
    }

    // ---- Cancellation ----

    @Test
    void theCancellationDeadlineIsTheCutoffBeforeTheStart() {
        assertThat(POLICY.cancellationDeadline(la("2026-11-11T10:00"))).isEqualTo(la("2026-11-11T09:45"));
    }

    // ---- Check-in ----

    @Test
    void theCheckInWindowRunsFromFifteenMinutesBeforeTheStartToFifteenMinutesAfterItBothIncluded() {
        Instant start = la("2026-11-11T10:00");
        Instant end = la("2026-11-11T12:00");

        assertThat(POLICY.checkInOpensAt(start)).isEqualTo(la("2026-11-11T09:45"));
        assertThat(POLICY.checkInClosesAt(start)).isEqualTo(la("2026-11-11T10:15"));
        for (Instant allowed : List.of(la("2026-11-11T09:45"), start, la("2026-11-11T10:15"))) {
            assertThatCode(() -> POLICY.checkCheckInTime(start, end, allowed)).as("at %s", allowed).doesNotThrowAnyException();
        }
        assertConflict(() -> POLICY.checkCheckInTime(start, end, la("2026-11-11T09:45").minusNanos(1_000)),
                ErrorCode.CHECK_IN_TOO_EARLY,
                "Check-in opens at 2026-11-11 09:45 -08:00 (America/Los_Angeles), 15 minutes before the reservation starts.");
        assertConflict(() -> POLICY.checkCheckInTime(start, end, la("2026-11-11T10:15").plusNanos(1_000)),
                ErrorCode.CHECK_IN_TOO_LATE,
                "Check-in closed at 2026-11-11 10:15 -08:00 (America/Los_Angeles), 15 minutes after the reservation started.");
    }

    @Test
    void aReservationThatHasEndedCanNoLongerBeCheckedInTo() {
        Instant start = la("2026-11-11T10:00");
        Instant end = la("2026-11-11T12:00");

        for (Instant late : List.of(end, end.plusSeconds(1), la("2026-11-12T10:00"))) {
            assertConflict(() -> POLICY.checkCheckInTime(start, end, late), ErrorCode.CHECK_IN_TOO_LATE,
                    "The reservation ended at 2026-11-11 12:00 -08:00 (America/Los_Angeles), so it can no longer be checked in to.");
        }
    }

    @Test
    void whenTheWindowClosesAsTheShortestReservationEndsItsEndStillComesFirst() {
        // closes-after may be one slot: then a 30-minute reservation's window closes at its very end,
        // which the interval excludes, so the last instant to check in is a microsecond before it.
        BookingPolicy policy = policy(LOS_ANGELES, new BookingPolicy.CheckIn(Duration.ofMinutes(15), Duration.ofMinutes(30)));
        Instant start = la("2026-11-11T10:00");
        Instant end = la("2026-11-11T10:30");

        assertThat(policy.checkInClosesAt(start)).isEqualTo(end);
        assertThatCode(() -> policy.checkCheckInTime(start, end, end.minusNanos(1_000))).doesNotThrowAnyException();
        assertConflict(() -> policy.checkCheckInTime(start, end, end), ErrorCode.CHECK_IN_TOO_LATE,
                "The reservation ended at 2026-11-11 10:30 -08:00 (America/Los_Angeles), so it can no longer be checked in to.");
    }

    @Test
    void aWindowThatOpensOrClosesAtTheStartSaysSo() {
        Instant start = la("2026-11-11T10:00");
        Instant end = la("2026-11-11T12:00");
        BookingPolicy fromTheStart = policy(LOS_ANGELES, new BookingPolicy.CheckIn(Duration.ZERO, Duration.ofMinutes(10)));
        BookingPolicy untilTheStart = policy(LOS_ANGELES, new BookingPolicy.CheckIn(Duration.ofMinutes(10), Duration.ZERO));

        assertConflict(() -> fromTheStart.checkCheckInTime(start, end, start.minusNanos(1_000)), ErrorCode.CHECK_IN_TOO_EARLY,
                "Check-in opens at 2026-11-11 10:00 -08:00 (America/Los_Angeles), when the reservation starts.");
        assertThatCode(() -> untilTheStart.checkCheckInTime(start, end, start)).doesNotThrowAnyException();
        assertConflict(() -> untilTheStart.checkCheckInTime(start, end, start.plusNanos(1_000)), ErrorCode.CHECK_IN_TOO_LATE,
                "Check-in closed at 2026-11-11 10:00 -08:00 (America/Los_Angeles), when the reservation started.");
    }

    @Test
    void theWindowIsElapsedTimeOnTheNightTheClocksGoForward() {
        // 8 March 2026: 02:00 PST jumps to 03:00 PDT. Fifteen minutes before 03:00 PDT is 01:45 PST.
        Instant start = la("2026-03-08T03:00");
        Instant end = la("2026-03-08T04:00");

        assertThat(start).isEqualTo(Instant.parse("2026-03-08T10:00:00Z"));
        assertThat(POLICY.checkInOpensAt(start)).isEqualTo(Instant.parse("2026-03-08T09:45:00Z"));
        assertThatCode(() -> POLICY.checkCheckInTime(start, end, Instant.parse("2026-03-08T09:45:00Z"))).doesNotThrowAnyException();
        assertConflict(() -> POLICY.checkCheckInTime(start, end, Instant.parse("2026-03-08T09:44:59.999999Z")),
                ErrorCode.CHECK_IN_TOO_EARLY,
                "Check-in opens at 2026-03-08 01:45 -08:00 (America/Los_Angeles), 15 minutes before the reservation starts.");
    }

    @Test
    void theWindowIsElapsedTimeOnTheNightTheClocksGoBackAndTheOffsetTellsTheTwo0145sApart() {
        // 1 November 2026: 02:00 PDT falls back to 01:00 PST. A reservation at the second 01:00 (PST,
        // 09:00 UTC) opens for check-in fifteen minutes earlier, at the first 01:45 (PDT, 08:45 UTC).
        Instant start = Instant.parse("2026-11-01T09:00:00Z");
        Instant end = Instant.parse("2026-11-01T10:00:00Z");

        assertThat(POLICY.checkInOpensAt(start)).isEqualTo(Instant.parse("2026-11-01T08:45:00Z"));
        assertConflict(() -> POLICY.checkCheckInTime(start, end, Instant.parse("2026-11-01T08:44:00Z")),
                ErrorCode.CHECK_IN_TOO_EARLY,
                "Check-in opens at 2026-11-01 01:45 -07:00 (America/Los_Angeles), 15 minutes before the reservation starts.");
        assertConflict(() -> POLICY.checkCheckInTime(start, end, Instant.parse("2026-11-01T09:16:00Z")),
                ErrorCode.CHECK_IN_TOO_LATE,
                "Check-in closed at 2026-11-01 01:15 -08:00 (America/Los_Angeles), 15 minutes after the reservation started.");
    }

    @Test
    void aReservationIsANoShowFromTheFirstInstantAfterItsWindowClosed() {
        Instant start = la("2026-11-11T10:00");
        Instant closes = POLICY.checkInClosesAt(start);

        // A confirmed reservation is a no-show at "now" when it started before noShowIfStartedBefore(now).
        assertThat(start.isBefore(POLICY.noShowIfStartedBefore(closes))).as("at the closing instant").isFalse();
        assertThat(start.isBefore(POLICY.noShowIfStartedBefore(closes.plusNanos(1_000)))).as("a microsecond later").isTrue();
        assertThat(POLICY.noShowIfStartedBefore(la("2026-11-11T10:15"))).isEqualTo(start);
    }

    // ---- Configuration ----

    @Test
    void theSettingsBindFromPropertiesWithTheirUsualFormats() {
        new ApplicationContextRunner()
                .withConfiguration(UserConfigurations.of(BookingConfig.class))
                .withPropertyValues("studyroom.booking.time-zone=Europe/Paris", "studyroom.booking.slot=15m",
                        "studyroom.booking.max-duration=2h", "studyroom.booking.horizon=2w",
                        "studyroom.booking.max-active-reservations=5", "studyroom.booking.cancellation-cutoff=0s",
                        "studyroom.booking.check-in.opens-before=PT10M", "studyroom.booking.check-in.closes-after=15m",
                        "studyroom.booking.lock-timeout=750ms",
                        "studyroom.booking.retry.max-attempts=1", "studyroom.booking.retry.initial-backoff=10ms",
                        "studyroom.booking.retry.max-backoff=10ms")
                .run(context -> {
                    BookingPolicy policy = context.getBean(BookingPolicy.class);
                    assertThat(policy.timeZone()).isEqualTo(ZoneId.of("Europe/Paris"));
                    assertThat(policy.slot()).isEqualTo(Duration.ofMinutes(15));
                    assertThat(policy.maxDuration()).isEqualTo(Duration.ofHours(2));
                    assertThat(policy.horizon()).isEqualTo(Period.ofWeeks(2));
                    assertThat(policy.maxActiveReservations()).isEqualTo(5);
                    assertThat(policy.cancellationCutoff()).isZero();
                    assertThat(policy.checkIn()).isEqualTo(new BookingPolicy.CheckIn(Duration.ofMinutes(10), Duration.ofMinutes(15)));
                    assertThat(policy.lockTimeout()).isEqualTo(Duration.ofMillis(750));
                    assertThat(policy.boundsLockWaits()).isTrue();
                    assertThat(policy.retry()).isEqualTo(new BookingPolicy.Retry(1, Duration.ofMillis(10), Duration.ofMillis(10)));
                });
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '|', value = {
            "studyroom.booking.slot=7m|slot must be a whole number of minutes that divides a day",
            "studyroom.booking.slot=90s|slot must be a whole number of minutes that divides a day",
            "studyroom.booking.slot=0m|slot must be a whole number of minutes that divides a day",
            "studyroom.booking.max-duration=PT4H10M|max-duration must be a whole number of slots",
            "studyroom.booking.max-duration=25h|max-duration must be a whole number of slots",
            "studyroom.booking.horizon=0d|horizon must be positive",
            "studyroom.booking.cancellation-cutoff=-1m|cancellation-cutoff must be between 0 and a day",
            "studyroom.booking.check-in.opens-before=-1m|check-in.opens-before must be whole minutes, from 0 to a day",
            "studyroom.booking.check-in.opens-before=25h|check-in.opens-before must be whole minutes, from 0 to a day",
            "studyroom.booking.check-in.opens-before=90s|check-in.opens-before must be whole minutes, from 0 to a day",
            "studyroom.booking.check-in.closes-after=-5m|check-in.closes-after must be whole minutes, 0 or more",
            "studyroom.booking.check-in.closes-after=PT15M0.5S|check-in.closes-after must be whole minutes, 0 or more",
            "studyroom.booking.check-in.closes-after=31m|check-in.closes-after must be at most one slot",
            "studyroom.booking.check-in.closes-after=|closesAfter",
            "studyroom.booking.lock-timeout=50ms|lock-timeout must be whole milliseconds, from 100ms to 1m, or 0",
            "studyroom.booking.lock-timeout=2m|lock-timeout must be whole milliseconds, from 100ms to 1m, or 0",
            "studyroom.booking.lock-timeout=PT1.0005S|lock-timeout must be whole milliseconds, from 100ms to 1m, or 0",
            "studyroom.booking.lock-timeout=-1s|lock-timeout must be whole milliseconds, from 100ms to 1m, or 0",
            "studyroom.booking.retry.max-backoff=10ms|retry backoffs must satisfy",
            "studyroom.booking.max-active-reservations=0|maxActiveReservations",
            "studyroom.booking.retry.max-attempts=11|maxAttempts",
            "studyroom.booking.time-zone=Mars/Olympus_Mons|time-zone"})
    void aSettingThatMakesNoSenseStopsTheApplicationFromStarting(String setting, String reason) {
        new ApplicationContextRunner()
                .withConfiguration(UserConfigurations.of(BookingConfig.class))
                .withPropertyValues(validSettings())
                .withPropertyValues(setting)
                .run(context -> assertThat(context).hasFailed().getFailure().satisfies(failure ->
                        assertThat(causes(failure)).contains(reason)));
    }

    @Test
    void aCheckInWindowOfASingleInstantStopsTheApplicationFromStarting() {
        new ApplicationContextRunner()
                .withConfiguration(UserConfigurations.of(BookingConfig.class))
                .withPropertyValues(validSettings())
                .withPropertyValues("studyroom.booking.check-in.opens-before=0", "studyroom.booking.check-in.closes-after=0")
                .run(context -> assertThat(context).hasFailed().getFailure().satisfies(failure -> assertThat(causes(failure))
                        .contains("check-in.opens-before and check-in.closes-after can't both be 0")));
    }

    @Test
    void aLockTimeoutOfZeroMeansNoBound() {
        new ApplicationContextRunner()
                .withConfiguration(UserConfigurations.of(BookingConfig.class))
                .withPropertyValues(validSettings())
                .withPropertyValues("studyroom.booking.lock-timeout=0")
                .run(context -> assertThat(context.getBean(BookingPolicy.class).boundsLockWaits()).isFalse());
        assertThat(POLICY.boundsLockWaits()).as("the default, 2 seconds").isTrue();
    }

    @Test
    void theDefaultsInApplicationYmlAreTheDocumentedOnes() throws IOException {
        List<PropertySource<?>> applicationYml = new YamlPropertySourceLoader()
                .load("application.yml", new ClassPathResource("application.yml"));

        new ApplicationContextRunner()
                .withConfiguration(UserConfigurations.of(BookingConfig.class))
                .withInitializer(context -> applicationYml.forEach(source -> context.getEnvironment().getPropertySources()
                        .addLast(source)))
                .run(context -> assertThat(context.getBean(BookingPolicy.class)).isEqualTo(POLICY));
    }

    @Test
    void durationsAndPeriodsReadAsEnglish() {
        assertThat(BookingPolicy.describe(Duration.ofMinutes(30))).isEqualTo("30 minutes");
        assertThat(BookingPolicy.describe(Duration.ofHours(1))).isEqualTo("1 hour");
        assertThat(BookingPolicy.describe(Duration.ofMinutes(90))).isEqualTo("1 hour 30 minutes");
        assertThat(BookingPolicy.describe(Duration.ofMinutes(1))).isEqualTo("1 minute");
        assertThat(BookingPolicy.describe(Duration.ZERO)).isEqualTo("0 minutes");
        assertThat(BookingPolicy.describe(Period.ofDays(1))).isEqualTo("1 day");
        assertThat(BookingPolicy.describe(Period.ofWeeks(2))).isEqualTo("14 days");
        assertThat(BookingPolicy.describe(Period.ofMonths(1))).isEqualTo("P1M");
    }

    // ---- Helpers ----

    static BookingPolicy policy(ZoneId zone) {
        return policy(zone, new BookingPolicy.CheckIn(Duration.ofMinutes(15), Duration.ofMinutes(15)));
    }

    static BookingPolicy policy(ZoneId zone, BookingPolicy.CheckIn checkIn) {
        return new BookingPolicy(zone, Duration.ofMinutes(30), Duration.ofHours(4), Period.ofDays(7), 3, Duration.ofMinutes(15),
                checkIn, Duration.ofSeconds(2), new BookingPolicy.Retry(3, Duration.ofMillis(50), Duration.ofMillis(500)));
    }

    private static String[] validSettings() {
        return new String[] {"studyroom.booking.time-zone=America/Los_Angeles", "studyroom.booking.slot=30m",
                "studyroom.booking.max-duration=4h", "studyroom.booking.horizon=7d",
                "studyroom.booking.max-active-reservations=3", "studyroom.booking.cancellation-cutoff=15m",
                "studyroom.booking.check-in.opens-before=15m", "studyroom.booking.check-in.closes-after=15m",
                "studyroom.booking.lock-timeout=2s",
                "studyroom.booking.retry.max-attempts=3", "studyroom.booking.retry.initial-backoff=50ms",
                "studyroom.booking.retry.max-backoff=500ms"};
    }

    /** A local date and time in Los Angeles, such as {@code 2026-11-11T10:00}; the earlier one in the repeated hour. */
    private static Instant la(String localDateTime) {
        return LocalDateTime.parse(localDateTime).atZone(LOS_ANGELES).toInstant();
    }

    private static void assertConflict(ThrowingCallable check, ErrorCode code, String detail) {
        ResourceConflictException refused = catchThrowableOfType(ResourceConflictException.class, check);
        assertThat(refused).as("refused with %s", code).isNotNull();
        assertThat(refused.getErrorCode()).isEqualTo(code);
        assertThat(refused.getErrorCode().status().value()).isEqualTo(409);
        if (detail != null) {
            assertThat(refused.getDetail()).isEqualTo(detail);
        }
    }

    private static void assertRefused(ThrowingCallable check, ErrorCode code,
            String detail) {
        BusinessRuleViolationException refused = catchThrowableOfType(BusinessRuleViolationException.class, check);
        assertThat(refused).as("refused with %s", code).isNotNull();
        assertThat(refused.getErrorCode()).isEqualTo(code);
        if (detail != null) {
            assertThat(refused.getDetail()).isEqualTo(detail);
        }
    }

    private static String causes(Throwable failure) {
        StringBuilder messages = new StringBuilder();
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            messages.append(cause.getMessage()).append('\n');
        }
        return messages.toString();
    }
}

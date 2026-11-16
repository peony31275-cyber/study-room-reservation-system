package com.studyroom.reservation;

import com.studyroom.common.error.BusinessRuleViolationException;
import com.studyroom.common.error.ErrorCode;
import com.studyroom.common.error.ResourceConflictException;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalTime;
import java.time.Period;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

/**
 * The booking rules, bound from {@code studyroom.booking.*} and checked at startup: the application
 * refuses to start with a rule that makes no sense, such as slots that don't divide a day. None of
 * them is in the database schema, so they change without a migration. PostgreSQL still decides
 * what no rule here can: whether the seat, or the student, is free.
 *
 * <p><strong>Where local time matters, it's the library's</strong> ({@link #timeZone}): opening
 * hours and the slot grid are wall-clock times there, and the booking horizon counts its calendar
 * days. Everything else compares instants. Clients may send any UTC offset; only the instant counts.
 *
 * <p><strong>The boundaries</strong>, each one tested:
 * <ul>
 *   <li><strong>Interval:</strong> half-open, [start, end), and the end is after the start.</li>
 *   <li><strong>Slot grid:</strong> start and end are whole multiples of {@link #slot} after local
 *       midnight, without seconds; with 30-minute slots, at :00 or :30.</li>
 *   <li><strong>Duration:</strong> the elapsed time from start to end, at most {@link #maxDuration}
 *       (inclusive). On the night the clocks go back, local 00:00 to 04:00 is five hours; on the night
 *       they go forward, three.</li>
 *   <li><strong>Not in the past:</strong> the start isn't before now. A reservation may start at the
 *       very instant it's made.</li>
 *   <li><strong>Horizon:</strong> the start is no later than the same local time {@link #horizon}
 *       later (inclusive). Calendar days, so across a daylight-saving change, seven days ahead can be
 *       167 or 169 hours ahead.</li>
 *   <li><strong>Opening hours:</strong> start and end fall on the same local date, the start at or
 *       after the opening time and the end at or before the closing time. Opening hours never cross
 *       midnight, so neither can a reservation.</li>
 *   <li><strong>Quota:</strong> at most {@link #maxActiveReservations} reservations per student that
 *       are {@code CONFIRMED} or {@code CHECKED_IN} and haven't ended (end after now), the new one
 *       included. Ended ones don't count, even before the lifecycle job has settled them.</li>
 *   <li><strong>Cancellation by the owner:</strong> while now is before start minus
 *       {@link #cancellationCutoff}: with a 15-minute cutoff, a reservation starting at 10:00 can be
 *       cancelled until 09:45, exclusive.</li>
 *   <li><strong>Check-in by the owner:</strong> from start minus {@link CheckIn#opensBefore} to start
 *       plus {@link CheckIn#closesAfter}, both instants included, and only before the end. With the
 *       defaults, a reservation starting at 10:00 can be checked in to from 09:45:00 to 10:15:00
 *       exactly. Elapsed time, like the duration: on the night the clocks go forward, a reservation
 *       at 03:00 can be checked in to from 01:45, a quarter of an hour earlier.</li>
 *   <li><strong>No-show:</strong> a {@code CONFIRMED} reservation once its check-in window has
 *       closed, from the first instant after start plus {@link CheckIn#closesAfter}: at 10:15:00
 *       exactly the owner may still check in, a microsecond later it's a no-show.</li>
 *   <li><strong>Completion:</strong> a {@code CHECKED_IN} reservation once it has ended, at its end
 *       (which the interval excludes).</li>
 * </ul>
 *
 * @param timeZone              the library's time zone
 * @param slot                  the booking grid: whole minutes that divide a day, such as 30 minutes
 * @param maxDuration           the longest reservation, a whole number of slots
 * @param horizon               how far ahead a reservation may start, in calendar days (or weeks)
 * @param maxActiveReservations how many reservations that haven't ended a student may hold
 * @param cancellationCutoff    how long before its start a student's reservation can no longer be
 *                              cancelled by the student; zero allows it until the start
 * @param checkIn               when the owner may check in, and so when a reservation they didn't
 *                              check in to becomes a no-show
 * @param lockTimeout          the longest a booking waits for any one lock (PostgreSQL's
 *                              {@code lock_timeout}, for the booking's transaction only): a booking
 *                              waiting longer is refused with 503 instead of holding its pooled
 *                              connection until the lock is released. Whole milliseconds, from 100
 *                              milliseconds to a minute; or zero, for no bound at all (PostgreSQL's
 *                              default), which also saves the statement that sets it.
 * @param retry                 how a booking is retried after a transient database failure
 */
@Validated
@ConfigurationProperties("studyroom.booking")
public record BookingPolicy(
        @NotNull ZoneId timeZone,
        @NotNull Duration slot,
        @NotNull Duration maxDuration,
        @NotNull Period horizon,
        @Min(1) @Max(100) int maxActiveReservations,
        @NotNull Duration cancellationCutoff,
        @NotNull @Valid CheckIn checkIn,
        @NotNull Duration lockTimeout,
        @NotNull @Valid Retry retry) {

    private static final Duration DAY = Duration.ofDays(1);
    private static final Duration SHORTEST_LOCK_TIMEOUT = Duration.ofMillis(100);
    private static final Duration LONGEST_LOCK_TIMEOUT = Duration.ofMinutes(1);
    private static final DateTimeFormatter LOCAL_TIME = DateTimeFormatter.ofPattern("HH:mm", Locale.ROOT);
    private static final DateTimeFormatter LOCAL_DATE_TIME =
            DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm", Locale.ROOT);
    /** With the offset: on the night the clocks go back, 01:45 happens twice. */
    private static final DateTimeFormatter LOCAL_DATE_TIME_OFFSET =
            DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm xxx", Locale.ROOT);

    /**
     * Checks what doesn't need annotations: the rules that tie values together. A missing value is
     * left to {@code @NotNull}, which reports it by name.
     */
    public BookingPolicy {
        if (slot != null) {
            require(!slot.isNegative() && !slot.isZero() && slot.toSecondsPart() == 0 && slot.toNanosPart() == 0
                    && DAY.toSeconds() % slot.toSeconds() == 0,
                    "slot must be a whole number of minutes that divides a day evenly, such as 15m or 30m");
        }
        if (slot != null && maxDuration != null) {
            require(maxDuration.compareTo(slot) >= 0 && maxDuration.compareTo(DAY) <= 0
                    && maxDuration.toSeconds() % slot.toSeconds() == 0 && maxDuration.toNanosPart() == 0,
                    "max-duration must be a whole number of slots, at least one and at most a day");
        }
        if (horizon != null) {
            require(!horizon.isNegative() && !horizon.isZero(), "horizon must be positive, such as 7d");
        }
        if (cancellationCutoff != null) {
            require(!cancellationCutoff.isNegative() && cancellationCutoff.compareTo(DAY) <= 0,
                    "cancellation-cutoff must be between 0 and a day");
        }
        if (checkIn != null && checkIn.closesAfter() != null && slot != null) {
            // So the window closes before the shortest reservation ends, or as it ends: never after it.
            require(checkIn.closesAfter().compareTo(slot) <= 0,
                    "check-in.closes-after must be at most one slot, the shortest reservation");
        }
        if (lockTimeout != null) {
            require(lockTimeout.isZero() || lockTimeout.compareTo(SHORTEST_LOCK_TIMEOUT) >= 0
                    && lockTimeout.compareTo(LONGEST_LOCK_TIMEOUT) <= 0 && lockTimeout.toNanosPart() % 1_000_000 == 0,
                    "lock-timeout must be whole milliseconds, from 100ms to 1m, or 0 for no bound");
        }
    }

    // ---- The rules ----

    /**
     * The rules a requested interval must follow whatever the room: order, the slot grid, the
     * duration, not in the past, within the horizon. They need no data, so a booking checks them
     * before it takes any lock.
     *
     * @throws BusinessRuleViolationException with {@code INVALID_TIME_RANGE},
     *         {@code RESERVATION_TOO_LONG}, {@code START_TIME_IN_PAST} or
     *         {@code BEYOND_BOOKING_HORIZON}, in this order of precedence
     */
    public void checkInterval(Instant start, Instant end, Instant now) {
        if (!end.isAfter(start)) {
            throw new BusinessRuleViolationException(ErrorCode.INVALID_TIME_RANGE, "endTime must be after startTime.");
        }
        if (!isOnSlotGrid(start) || !isOnSlotGrid(end)) {
            throw new BusinessRuleViolationException(ErrorCode.INVALID_TIME_RANGE, "startTime and endTime must be on the "
                    + slot.toMinutes() + "-minute grid of the library's time zone (" + timeZone.getId() + "), such as "
                    + exampleSlots() + ", without seconds.");
        }
        if (Duration.between(start, end).compareTo(maxDuration) > 0) {
            throw new BusinessRuleViolationException(ErrorCode.RESERVATION_TOO_LONG,
                    "A reservation may last at most " + describe(maxDuration) + ".");
        }
        if (start.isBefore(now)) {
            throw new BusinessRuleViolationException(ErrorCode.START_TIME_IN_PAST, "startTime has already passed.");
        }
        Instant latestStart = latestStart(now);
        if (start.isAfter(latestStart)) {
            throw new BusinessRuleViolationException(ErrorCode.BEYOND_BOOKING_HORIZON, "A reservation may start at most "
                    + describe(horizon) + " ahead: right now, no later than "
                    + latestStart.atZone(timeZone).format(LOCAL_DATE_TIME) + " (" + timeZone.getId() + ").");
        }
    }

    /**
     * The interval lies within the room's opening hours of a single local day: the start at or after
     * {@code opensAt}, the end at or before {@code closesAt}, both on the same date.
     *
     * @throws BusinessRuleViolationException with {@code OUTSIDE_OPENING_HOURS}
     */
    public void checkOpeningHours(Instant start, Instant end, LocalTime opensAt, LocalTime closesAt) {
        ZonedDateTime localStart = start.atZone(timeZone);
        ZonedDateTime localEnd = end.atZone(timeZone);
        boolean sameDay = localStart.toLocalDate().equals(localEnd.toLocalDate());
        if (!sameDay || localStart.toLocalTime().isBefore(opensAt) || localEnd.toLocalTime().isAfter(closesAt)) {
            throw new BusinessRuleViolationException(ErrorCode.OUTSIDE_OPENING_HOURS, "The room is open from "
                    + opensAt.format(LOCAL_TIME) + " to " + closesAt.format(LOCAL_TIME) + " (" + timeZone.getId()
                    + "), and a reservation must lie within the opening hours of a single day.");
        }
    }

    /** The latest instant a reservation made at {@code now} may start: the same local time, {@link #horizon} later. */
    public Instant latestStart(Instant now) {
        return now.atZone(timeZone).plus(horizon).toInstant();
    }

    /** Until when, exclusive, the owner may cancel a reservation that starts at {@code start}. */
    public Instant cancellationDeadline(Instant start) {
        return start.minus(cancellationCutoff);
    }

    /** The first instant the owner may check in to a reservation that starts at {@code start}. */
    public Instant checkInOpensAt(Instant start) {
        return start.minus(checkIn.opensBefore());
    }

    /**
     * The last instant, inclusive, the owner may check in to a reservation that starts at
     * {@code start}. A {@code CONFIRMED} reservation is a no-show from the next instant on.
     */
    public Instant checkInClosesAt(Instant start) {
        return start.plus(checkIn.closesAfter());
    }

    /**
     * The owner may check in at {@code now} to a reservation of [{@code start}, {@code end}): within
     * its window, both instants included, and before its end. Its status is the caller's to check.
     *
     * @throws ResourceConflictException {@code CHECK_IN_TOO_EARLY} before the window opens;
     *         {@code CHECK_IN_TOO_LATE} once it has closed, or once the reservation has ended
     */
    public void checkCheckInTime(Instant start, Instant end, Instant now) {
        Instant opensAt = checkInOpensAt(start);
        Instant closesAt = checkInClosesAt(start);
        if (now.isBefore(opensAt)) {
            throw new ResourceConflictException(ErrorCode.CHECK_IN_TOO_EARLY, "Check-in opens at " + describeLocal(opensAt)
                    + (checkIn.opensBefore().isZero() ? ", when the reservation starts."
                            : ", " + describe(checkIn.opensBefore()) + " before the reservation starts."));
        }
        if (!now.isBefore(end)) {
            throw new ResourceConflictException(ErrorCode.CHECK_IN_TOO_LATE, "The reservation ended at "
                    + describeLocal(end) + ", so it can no longer be checked in to.");
        }
        if (now.isAfter(closesAt)) {
            throw new ResourceConflictException(ErrorCode.CHECK_IN_TOO_LATE, "Check-in closed at " + describeLocal(closesAt)
                    + (checkIn.closesAfter().isZero() ? ", when the reservation started."
                            : ", " + describe(checkIn.closesAfter()) + " after the reservation started."));
        }
    }

    /**
     * The instant before which a {@code CONFIRMED} reservation must have started to be a no-show at
     * {@code now}: a reservation that starts before it had its check-in window close before now.
     * Exact, with no rounding: start plus {@link CheckIn#closesAfter} is before {@code now} exactly
     * when start is before {@code now} minus it.
     */
    public Instant noShowIfStartedBefore(Instant now) {
        return now.minus(checkIn.closesAfter());
    }

    /** Whether bookings bound their lock waits: unless {@link #lockTimeout} is zero. */
    boolean boundsLockWaits() {
        return !lockTimeout.isZero();
    }

    /**
     * Whether the instant is on the slot grid of the library's time zone: no seconds, a multiple of the slot.
     * An instant whose local date in that zone is beyond {@link java.time.LocalDate}'s range (around the year
     * ±999,999,999, which a request may still name) is on no grid: it's refused as an invalid time, never a
     * {@link DateTimeException} and a 500.
     */
    boolean isOnSlotGrid(Instant instant) {
        LocalTime local;
        try {
            local = instant.atZone(timeZone).toLocalTime();
        } catch (DateTimeException beyondTheCalendar) {
            return false;
        }
        return local.getNano() == 0 && local.toSecondOfDay() % slot.toSeconds() == 0;
    }

    /** "30 minutes", "4 hours", "1 hour 30 minutes". */
    static String describe(Duration duration) {
        long hours = duration.toHours();
        int minutes = duration.toMinutesPart();
        String hourText = hours == 0 ? "" : hours + (hours == 1 ? " hour" : " hours");
        String minuteText = minutes == 0 ? "" : minutes + (minutes == 1 ? " minute" : " minutes");
        return hourText.isEmpty() ? (minuteText.isEmpty() ? "0 minutes" : minuteText)
                : minuteText.isEmpty() ? hourText : hourText + " " + minuteText;
    }

    /** "7 days", "2 weeks"-style text for the usual horizons; ISO-8601 otherwise. */
    static String describe(Period period) {
        if (period.getYears() == 0 && period.getMonths() == 0) {
            return period.getDays() + (period.getDays() == 1 ? " day" : " days");
        }
        return period.toString();
    }

    private String exampleSlots() {
        LocalTime ten = LocalTime.of(10, 0);
        return ten.format(LOCAL_TIME) + " or " + ten.plus(slot).format(LOCAL_TIME);
    }

    /** "2026-11-11 09:45 -08:00 (America/Los_Angeles)": the library's local time, with its offset. */
    private String describeLocal(Instant instant) {
        return instant.atZone(timeZone).format(LOCAL_DATE_TIME_OFFSET) + " (" + timeZone.getId() + ")";
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new IllegalArgumentException("studyroom.booking: " + message);
        }
    }

    /**
     * Retries of a booking whose transaction PostgreSQL aborted for a transient reason: a deadlock
     * ({@code 40P01}) or a serialization failure ({@code 40001}).
     *
     * @param maxAttempts    attempts in all, the first included: 1 means no retry
     * @param initialBackoff the wait before the first retry; each further retry waits twice as long,
     *                       up to {@code maxBackoff}, and every wait is shortened by a random amount
     *                       of up to half, so that retries of colliding requests drift apart
     * @param maxBackoff     the longest wait
     */
    public record Retry(
            @Min(1) @Max(10) int maxAttempts,
            @NotNull Duration initialBackoff,
            @NotNull Duration maxBackoff) {

        public Retry {
            if (initialBackoff != null && maxBackoff != null) {
                require(!initialBackoff.isNegative() && maxBackoff.compareTo(initialBackoff) >= 0
                        && maxBackoff.compareTo(Duration.ofSeconds(10)) <= 0,
                        "retry backoffs must satisfy 0 <= initial-backoff <= max-backoff <= 10s");
            }
        }
    }

    /**
     * The owner's check-in window around a reservation's start: from {@code opensBefore} before it
     * to {@code closesAfter} after it, both instants included. A {@code CONFIRMED} reservation still
     * not checked in to once the window has closed is a no-show, and the lifecycle job records it.
     *
     * @param opensBefore how long before the start check-in opens: whole minutes, at most a day
     * @param closesAfter how long after the start check-in closes: whole minutes, at most one slot
     *                    (checked by {@link BookingPolicy}), so the window never outlasts the
     *                    shortest reservation
     */
    public record CheckIn(@NotNull Duration opensBefore, @NotNull Duration closesAfter) {

        public CheckIn {
            if (opensBefore != null) {
                require(isWholeMinutes(opensBefore) && opensBefore.compareTo(DAY) <= 0,
                        "check-in.opens-before must be whole minutes, from 0 to a day");
            }
            if (closesAfter != null) {
                require(isWholeMinutes(closesAfter), "check-in.closes-after must be whole minutes, 0 or more");
            }
            if (opensBefore != null && closesAfter != null) {
                require(!opensBefore.isZero() || !closesAfter.isZero(),
                        "check-in.opens-before and check-in.closes-after can't both be 0: the window would be a single instant");
            }
        }

        private static boolean isWholeMinutes(Duration duration) {
            return !duration.isNegative() && duration.toSecondsPart() == 0 && duration.toNanosPart() == 0;
        }
    }
}

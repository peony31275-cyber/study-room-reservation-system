package com.studyroom.reservation;

import com.studyroom.common.error.BusinessRuleViolationException;
import com.studyroom.common.error.ErrorCode;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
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
 * </ul>
 *
 * @param timeZone              the library's time zone
 * @param slot                  the booking grid: whole minutes that divide a day, such as 30 minutes
 * @param maxDuration           the longest reservation, a whole number of slots
 * @param horizon               how far ahead a reservation may start, in calendar days (or weeks)
 * @param maxActiveReservations how many reservations that haven't ended a student may hold
 * @param cancellationCutoff    how long before its start a student's reservation can no longer be
 *                              cancelled by the student; zero allows it until the start
 * @param lockTimeout           the longest a booking waits for any one lock (PostgreSQL's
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
        @NotNull Duration lockTimeout,
        @NotNull @Valid Retry retry) {

    private static final Duration DAY = Duration.ofDays(1);
    private static final Duration SHORTEST_LOCK_TIMEOUT = Duration.ofMillis(100);
    private static final Duration LONGEST_LOCK_TIMEOUT = Duration.ofMinutes(1);
    private static final DateTimeFormatter LOCAL_TIME = DateTimeFormatter.ofPattern("HH:mm", Locale.ROOT);
    private static final DateTimeFormatter LOCAL_DATE_TIME =
            DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm", Locale.ROOT);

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

    /** Whether bookings bound their lock waits: unless {@link #lockTimeout} is zero. */
    boolean boundsLockWaits() {
        return !lockTimeout.isZero();
    }

    /** Whether the instant is on the slot grid of the library's time zone: no seconds, a multiple of the slot. */
    boolean isOnSlotGrid(Instant instant) {
        LocalTime local = instant.atZone(timeZone).toLocalTime();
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
}

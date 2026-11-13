package com.studyroom.reservation;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

/**
 * How the lifecycle job runs ({@link ReservationLifecycle}), bound from {@code studyroom.lifecycle.*}
 * and checked at startup. When it changes a reservation is a booking rule, not one of these settings:
 * {@link BookingPolicy#checkInClosesAt} and the reservation's end.
 *
 * @param enabled   whether this instance runs the job on a schedule; off in the tests, which run it
 *                  themselves, at the instants they choose
 * @param interval  the pause from the end of one run to the start of the next: whole milliseconds,
 *                  from a second to an hour. It bounds how long a seat nobody checked in to stays
 *                  blocked after its check-in window has closed, and how long a checked-in reservation
 *                  that has ended still shows as {@code CHECKED_IN}.
 * @param batchSize the most reservations one transaction changes, from 1 to 1,000
 */
@Validated
@ConfigurationProperties("studyroom.lifecycle")
record LifecycleSettings(
        @DefaultValue("true") boolean enabled,
        @NotNull Duration interval,
        @Min(1) @Max(1000) int batchSize) {

    private static final Duration SHORTEST_INTERVAL = Duration.ofSeconds(1);
    private static final Duration LONGEST_INTERVAL = Duration.ofHours(1);

    LifecycleSettings {
        if (interval != null && (interval.compareTo(SHORTEST_INTERVAL) < 0 || interval.compareTo(LONGEST_INTERVAL) > 0
                || interval.toNanosPart() % 1_000_000 != 0)) {
            throw new IllegalArgumentException("studyroom.lifecycle: interval must be whole milliseconds, from 1s to 1h");
        }
    }
}

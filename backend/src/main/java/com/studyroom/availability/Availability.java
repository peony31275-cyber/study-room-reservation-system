package com.studyroom.availability;

import java.time.LocalTime;
import java.util.Objects;

/**
 * A room's availability for one interval, as PostgreSQL answered it ({@link AvailabilityQuery}): the
 * response, and the room's opening hours that the interval was checked against. The hours aren't part
 * of the response; they let an answer from the cache be checked against them again, exactly as a
 * fresh one was. What the cache stores.
 *
 * @param opensAt  the room's opening time, a wall-clock time in the library's time zone
 * @param closesAt the room's closing time
 */
record Availability(RoomAvailabilityResponse response, LocalTime opensAt, LocalTime closesAt) {

    Availability {
        Objects.requireNonNull(response, "response");
        Objects.requireNonNull(opensAt, "opensAt");
        Objects.requireNonNull(closesAt, "closesAt");
    }
}

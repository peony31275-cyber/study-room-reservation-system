package com.studyroom.support;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;

/** A {@link Clock} that tests can set and advance. Safe to share between threads. */
public final class MutableClock extends Clock {

    private final AtomicReference<Instant> current;
    private final ZoneId zone;

    public MutableClock(Instant initial) {
        this(new AtomicReference<>(Objects.requireNonNull(initial, "initial")), ZoneOffset.UTC);
    }

    private MutableClock(AtomicReference<Instant> current, ZoneId zone) {
        this.current = current;
        this.zone = zone;
    }

    public void setInstant(Instant instant) {
        current.set(Objects.requireNonNull(instant, "instant"));
    }

    public void advanceBy(Duration duration) {
        Objects.requireNonNull(duration, "duration");
        current.updateAndGet(instant -> instant.plus(duration));
    }

    @Override
    public Instant instant() {
        return current.get();
    }

    @Override
    public ZoneId getZone() {
        return zone;
    }

    /** Returns a clock that shares this clock's time but reports a different zone. */
    @Override
    public Clock withZone(ZoneId newZone) {
        return new MutableClock(current, newZone);
    }
}

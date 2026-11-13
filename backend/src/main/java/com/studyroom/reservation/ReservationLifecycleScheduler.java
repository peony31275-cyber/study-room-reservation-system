package com.studyroom.reservation;

import java.time.Clock;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * Runs the lifecycle job ({@link ReservationLifecycle}) on a schedule, at the application clock's
 * time: every {@code studyroom.lifecycle.interval}, counted from the end of one run to the start of
 * the next (a fixed delay), so one instance's runs never overlap, and a long run delays the next one
 * instead of piling up behind it. The first run starts as soon as the application has started, which
 * settles whatever became due while it was down.
 *
 * <p>Created only while {@code studyroom.lifecycle.enabled} is true ({@link LifecycleConfig}).
 * Several instances may each run it: their batches skip each other's locked rows.
 */
class ReservationLifecycleScheduler {

    private final ReservationLifecycle lifecycle;
    private final Clock clock;

    ReservationLifecycleScheduler(ReservationLifecycle lifecycle, Clock clock) {
        this.lifecycle = lifecycle;
        this.clock = clock;
    }

    /** One run. It never throws: failures are logged and counted, and the schedule goes on. */
    @Scheduled(fixedDelayString = "${studyroom.lifecycle.interval}")
    void runOnSchedule() {
        lifecycle.run(clock.instant());
    }
}

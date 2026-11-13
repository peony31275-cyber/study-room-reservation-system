package com.studyroom.reservation;

import java.time.Instant;
import org.springframework.context.ApplicationContext;

/**
 * Runs an application context's lifecycle job at an instant the test chooses, for tests outside this
 * package (the job is package-private). No test context runs it on a schedule.
 */
public final class TestLifecycle {

    private TestLifecycle() {
    }

    /** One run at {@code now}, exactly as the scheduler would make it. */
    public static void runAt(ApplicationContext context, Instant now) {
        context.getBean(ReservationLifecycle.class).run(now);
    }
}

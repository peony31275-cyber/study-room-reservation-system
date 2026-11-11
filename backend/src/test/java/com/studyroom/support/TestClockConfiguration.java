package com.studyroom.support;

import java.time.Instant;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;

/** Replaces the system clock with a {@link MutableClock} that tests control. */
@TestConfiguration(proxyBeanMethods = false)
public class TestClockConfiguration {

    /** Where the test clock starts. Whole microseconds, the precision of PostgreSQL's timestamptz. */
    public static final Instant START = Instant.parse("2026-11-10T15:30:00.123456Z");

    @Bean
    MutableClock clock() {
        return new MutableClock(START);
    }
}

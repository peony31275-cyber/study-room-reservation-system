package com.studyroom.support;

import java.time.Instant;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;

/**
 * Replaces the system clock with a {@link MutableClock} that tests control. In a test slice it's the
 * only clock. In a complete application context it's {@code @Primary}, so it wins over
 * {@code ClockConfig}'s system clock everywhere a {@code Clock} is injected: auditing, tokens, error
 * timestamps and the booking rules alike. Its bean name differs from that one's, so neither replaces
 * the other's definition.
 */
@TestConfiguration(proxyBeanMethods = false)
public class TestClockConfiguration {

    /** Where the test clock starts. Whole microseconds, the precision of PostgreSQL's timestamptz. */
    public static final Instant START = Instant.parse("2026-11-10T15:30:00.123456Z");

    @Bean
    @Primary
    MutableClock testClock() {
        return new MutableClock(START);
    }
}

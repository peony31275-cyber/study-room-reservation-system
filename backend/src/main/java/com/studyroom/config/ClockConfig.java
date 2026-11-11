package com.studyroom.config;

import java.time.Clock;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Provides the application's single source of the current time. Code that needs "now" injects
 * this {@link Clock} instead of calling {@code Instant.now()}, so tests can control time.
 */
@Configuration(proxyBeanMethods = false)
public class ClockConfig {

    @Bean
    Clock clock() {
        return Clock.systemUTC();
    }
}

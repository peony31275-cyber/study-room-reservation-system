package com.studyroom.reservation;

import java.time.Clock;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * Binds and checks the lifecycle job's settings, {@code studyroom.lifecycle.*}
 * ({@link LifecycleSettings}), and schedules the job unless {@code studyroom.lifecycle.enabled} is
 * false. Then no scheduler exists at all: no thread, no run, nothing but {@link ReservationLifecycle}
 * itself, which the tests call directly.
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(LifecycleSettings.class)
class LifecycleConfig {

    /** Scheduling, switched on here only: no other part of the application runs on a schedule. */
    @Configuration(proxyBeanMethods = false)
    @EnableScheduling
    @ConditionalOnBooleanProperty(name = "studyroom.lifecycle.enabled", matchIfMissing = true)
    static class Schedule {

        @Bean
        ReservationLifecycleScheduler reservationLifecycleScheduler(ReservationLifecycle lifecycle, Clock clock) {
            return new ReservationLifecycleScheduler(lifecycle, clock);
        }
    }
}

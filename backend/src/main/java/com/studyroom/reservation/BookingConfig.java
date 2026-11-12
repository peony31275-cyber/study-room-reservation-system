package com.studyroom.reservation;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;

/** Binds and checks the booking rules, {@code studyroom.booking.*} ({@link BookingPolicy}). */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(BookingPolicy.class)
class BookingConfig {
}

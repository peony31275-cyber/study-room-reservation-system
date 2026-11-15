package com.studyroom.availability;

import static com.studyroom.support.BookingFixture.MAIN;
import static org.assertj.core.api.Assertions.assertThat;

import com.studyroom.support.BookingApiTest;
import com.studyroom.support.BookingFixture;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;

/**
 * The availability scenarios ({@link AvailabilityScenarios}) with caching off, the default: every
 * request reads PostgreSQL, exactly as before caching existed.
 */
@BookingApiTest
class AvailabilityIT extends AvailabilityScenarios {

    @Autowired
    private ApplicationContext context;

    @Autowired
    private AvailabilityService service;

    @Autowired
    private BookingFixture fixture;

    @Autowired
    private MeterRegistry meters;

    @Test
    void withCachingOffNothingOfTheCacheExists() {
        assertThat(service.isCaching()).isFalse();
        assertThat(context.getBeansOfType(AvailabilityCache.class)).isEmpty();
        assertThat(context.getBeansOfType(AvailabilityInvalidation.class)).isEmpty();
    }

    @Test
    void withCachingOffEveryLookIsAnAvailabilityQueryOfPostgres() {
        long room = fixture.reset().room(MAIN);
        Instant ten = fixture.at(1, "10:00");
        Instant noon = fixture.at(1, "12:00");
        long before = meters.get(AvailabilityQuery.QUERIES_METRIC).timer().count();

        service.findAvailableSeats(room, ten, noon);
        service.findAvailableSeats(room, ten, noon);

        assertThat(meters.get(AvailabilityQuery.QUERIES_METRIC).timer().count() - before).isEqualTo(2);
    }
}

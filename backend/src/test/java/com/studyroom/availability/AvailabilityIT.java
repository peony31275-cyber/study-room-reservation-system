package com.studyroom.availability;

import static org.assertj.core.api.Assertions.assertThat;

import com.studyroom.support.BookingApiTest;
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

    @Test
    void withCachingOffNothingOfTheCacheExists() {
        assertThat(service.isCaching()).isFalse();
        assertThat(context.getBeansOfType(AvailabilityCache.class)).isEmpty();
        assertThat(context.getBeansOfType(AvailabilityInvalidation.class)).isEmpty();
    }
}

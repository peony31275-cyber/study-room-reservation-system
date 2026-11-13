package com.studyroom.availability;

import static org.assertj.core.api.Assertions.assertThat;

import com.studyroom.support.CachedBookingApiTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * The availability scenarios ({@link AvailabilityScenarios}) with the Redis cache switched on: each
 * must come out exactly as it does from PostgreSQL alone ({@link AvailabilityIT}), the validation,
 * the 404s and the SQL of a miss included. What the cache itself does is
 * {@link AvailabilityCacheIT}'s.
 */
@CachedBookingApiTest
class CachedAvailabilityIT extends AvailabilityScenarios {

    @Autowired
    private AvailabilityService service;

    @Test
    void withCachingOnAnswersGoThroughTheCache() {
        assertThat(service.isCaching()).isTrue();
    }
}

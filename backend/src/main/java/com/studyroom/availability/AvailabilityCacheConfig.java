package com.studyroom.availability;

import com.studyroom.cache.CacheSettings;
import com.studyroom.cache.RedisCircuitBreaker;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.core.StringRedisTemplate;

/**
 * The availability cache and its invalidation, only when {@code studyroom.cache.enabled} is true.
 * Otherwise neither exists, and {@link AvailabilityService} asks PostgreSQL for every request, exactly
 * as before caching.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnBooleanProperty("studyroom.cache.enabled")
class AvailabilityCacheConfig {

    @Bean
    AvailabilityCache availabilityCache(StringRedisTemplate redis, RedisCircuitBreaker breaker, CacheSettings settings,
            MeterRegistry meters) {
        return new AvailabilityCache(redis, breaker, settings.availabilityTtl(), meters);
    }

    @Bean
    AvailabilityInvalidation availabilityInvalidation(AvailabilityCache cache, MeterRegistry meters) {
        return new AvailabilityInvalidation(cache, meters);
    }
}

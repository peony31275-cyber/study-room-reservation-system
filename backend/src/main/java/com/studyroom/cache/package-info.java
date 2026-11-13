/**
 * The optional Redis cache's infrastructure (Phase 3, Step 16): its settings
 * ({@code studyroom.cache.*}, {@link com.studyroom.cache.CacheSettings}), the Redis client's
 * adjustments, and the circuit breaker that keeps a Redis outage from slowing requests down
 * ({@link com.studyroom.cache.RedisCircuitBreaker}).
 *
 * <p>Caching is off by default, and nothing here or anywhere else needs Redis then. What is cached,
 * and when it's invalidated, belongs to the module that owns the data: availability's cache is
 * {@code com.studyroom.availability.AvailabilityCache}. Redis is never the authority for anything:
 * PostgreSQL decides every booking, and Redis only spares it repeated reads.
 */
package com.studyroom.cache;

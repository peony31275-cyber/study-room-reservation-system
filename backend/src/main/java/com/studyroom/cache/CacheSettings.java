package com.studyroom.cache;

import jakarta.validation.constraints.NotNull;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

/**
 * The optional Redis cache, bound from {@code studyroom.cache.*} and checked at startup. Where Redis
 * is, and how to reach it, are Spring Boot's settings: {@code spring.data.redis.*}.
 *
 * @param enabled         whether the application caches at all. Off by default: then nothing
 *                        connects to Redis, and every read goes to PostgreSQL exactly as it did
 *                        before caching existed.
 * @param availabilityTtl how long Redis keeps a cached availability answer: whole milliseconds, from
 *                        1s to 5m. Every change the application commits invalidates the room's answers
 *                        at once, so this bounds only how stale an answer can get when an invalidation
 *                        is lost (Redis unreachable when it was due, a change made outside the
 *                        application, an instance that died between its commit and its invalidation).
 * @param failureBackoff  after a failed Redis call, how long the application leaves Redis alone,
 *                        answering from PostgreSQL, before it tries again; also the longest pause
 *                        between the Redis client's reconnection attempts. Whole milliseconds, from
 *                        100ms to 1m.
 */
@Validated
@ConfigurationProperties("studyroom.cache")
public record CacheSettings(
        @DefaultValue("false") boolean enabled,
        @NotNull Duration availabilityTtl,
        @NotNull Duration failureBackoff) {

    private static final Duration SHORTEST_TTL = Duration.ofSeconds(1);
    private static final Duration LONGEST_TTL = Duration.ofMinutes(5);
    private static final Duration SHORTEST_BACKOFF = Duration.ofMillis(100);
    private static final Duration LONGEST_BACKOFF = Duration.ofMinutes(1);

    public CacheSettings {
        if (availabilityTtl != null && !isWholeMillisWithin(availabilityTtl, SHORTEST_TTL, LONGEST_TTL)) {
            throw new IllegalArgumentException("studyroom.cache: availability-ttl must be whole milliseconds, from 1s to 5m");
        }
        if (failureBackoff != null && !isWholeMillisWithin(failureBackoff, SHORTEST_BACKOFF, LONGEST_BACKOFF)) {
            throw new IllegalArgumentException("studyroom.cache: failure-backoff must be whole milliseconds, from 100ms to 1m");
        }
    }

    private static boolean isWholeMillisWithin(Duration duration, Duration shortest, Duration longest) {
        return duration.compareTo(shortest) >= 0 && duration.compareTo(longest) <= 0
                && duration.toNanosPart() % 1_000_000 == 0;
    }
}

package com.studyroom.cache;

import io.lettuce.core.ClientOptions;
import io.lettuce.core.resource.Delay;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.data.redis.autoconfigure.ClientResourcesBuilderCustomizer;
import org.springframework.boot.data.redis.autoconfigure.LettuceClientOptionsBuilderCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Binds and checks the cache's settings, {@code studyroom.cache.*} ({@link CacheSettings}), and,
 * only when {@code studyroom.cache.enabled} is true, adapts the Redis client to a cache that must
 * never hold a request up.
 *
 * <p>With caching off, Spring Boot still defines its Redis connection factory, but nothing ever asks
 * it for a connection: no connection is opened, and the Redis health indicator is switched off in
 * {@code application.yml}, so a Redis that isn't running changes nothing.
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(CacheSettings.class)
class CacheConfig {

    /** The Redis client as the cache needs it. Spring Boot's own settings (host, timeouts) still apply. */
    @Configuration(proxyBeanMethods = false)
    @ConditionalOnBooleanProperty("studyroom.cache.enabled")
    static class RedisClient {

        /**
         * While the connection is down, a command fails at once, instead of waiting in the client's
         * queue for a reconnection until it times out: the caller answers from PostgreSQL without
         * delay, and nothing written during an outage reaches Redis later, out of order.
         */
        @Bean
        LettuceClientOptionsBuilderCustomizer rejectCommandsWhileDisconnected() {
            return options -> options.disconnectedBehavior(ClientOptions.DisconnectedBehavior.REJECT_COMMANDS);
        }

        /**
         * Reconnection attempts at most {@code failure-backoff} apart, so caching resumes about that
         * soon after Redis does. The client's default lets the pause grow to 30 seconds.
         */
        @Bean
        ClientResourcesBuilderCustomizer boundedReconnectDelay(CacheSettings settings) {
            return resources -> resources.reconnectDelay(
                    Delay.exponential(Duration.ZERO, settings.failureBackoff(), 2, TimeUnit.MILLISECONDS));
        }

        @Bean
        RedisCircuitBreaker redisCircuitBreaker(CacheSettings settings, MeterRegistry meters) {
            return new RedisCircuitBreaker(settings.failureBackoff(), meters);
        }
    }
}

package com.studyroom.cache;

import static org.assertj.core.api.Assertions.assertThat;

import io.lettuce.core.ClientOptions;
import io.lettuce.core.resource.ClientResources;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.stream.LongStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.context.annotation.UserConfigurations;
import org.springframework.boot.data.redis.autoconfigure.DataRedisAutoConfiguration;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;

/**
 * The cache's settings and the Redis client's adjustments, in a context of their own with Spring
 * Boot's Redis auto-configuration and no Redis anywhere (the connection factory connects only when
 * asked for a connection, which nothing here does): off by default, nothing of the cache exists then;
 * on, commands fail at once while disconnected, reconnection attempts are at most the backoff apart,
 * and Boot's timeouts stay as configured; settings that make no sense stop the application.
 */
class CacheConfigTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(UserConfigurations.of(CacheConfig.class))
            .withConfiguration(AutoConfigurations.of(DataRedisAutoConfiguration.class))
            .withBean(MeterRegistry.class, SimpleMeterRegistry::new)
            .withPropertyValues("studyroom.cache.availability-ttl=15s", "studyroom.cache.failure-backoff=1s",
                    "spring.data.redis.timeout=250ms", "spring.data.redis.connect-timeout=500ms");

    @Test
    void offByDefaultNothingOfTheCacheExists() {
        runner.run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context.getBean(CacheSettings.class).enabled()).isFalse();
            assertThat(context).doesNotHaveBean(RedisCircuitBreaker.class);
            ClientOptions options = clientOptions(context.getBean(LettuceConnectionFactory.class));
            assertThat(options.getDisconnectedBehavior()).as("the client as Boot makes it")
                    .isEqualTo(ClientOptions.DisconnectedBehavior.DEFAULT);
        });
    }

    @Test
    void onCommandsFailAtOnceWhileDisconnectedAndBootsTimeoutsStay() {
        runner.withPropertyValues("studyroom.cache.enabled=true").run(context -> {
            assertThat(context).hasSingleBean(RedisCircuitBreaker.class);
            LettuceConnectionFactory factory = context.getBean(LettuceConnectionFactory.class);
            ClientOptions options = clientOptions(factory);

            assertThat(options.getDisconnectedBehavior()).isEqualTo(ClientOptions.DisconnectedBehavior.REJECT_COMMANDS);
            assertThat(options.isAutoReconnect()).isTrue();
            assertThat(options.getSocketOptions().getConnectTimeout()).isEqualTo(Duration.ofMillis(500));
            assertThat(options.getTimeoutOptions().isTimeoutCommands()).isTrue();
            assertThat(factory.getClientConfiguration().getCommandTimeout()).isEqualTo(Duration.ofMillis(250));
        });
    }

    @Test
    void onReconnectionAttemptsAreAtMostTheBackoffApart() {
        runner.withPropertyValues("studyroom.cache.enabled=true", "studyroom.cache.failure-backoff=800ms").run(context -> {
            ClientResources resources = context.getBean(ClientResources.class);
            List<Duration> delays = LongStream.rangeClosed(1, 40).mapToObj(attempt -> resources.reconnectDelay()
                    .createDelay(attempt)).toList();

            assertThat(delays).allSatisfy(delay -> assertThat(delay).isLessThanOrEqualTo(Duration.ofMillis(800)));
            assertThat(delays.getFirst()).isLessThan(Duration.ofMillis(10));
            assertThat(delays.getLast()).isEqualTo(Duration.ofMillis(800));
        });
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '|', value = {
            "studyroom.cache.availability-ttl=0s|availability-ttl must be whole milliseconds, from 1s to 5m",
            "studyroom.cache.availability-ttl=999ms|availability-ttl must be whole milliseconds, from 1s to 5m",
            "studyroom.cache.availability-ttl=6m|availability-ttl must be whole milliseconds, from 1s to 5m",
            "studyroom.cache.availability-ttl=PT1.0000001S|availability-ttl must be whole milliseconds, from 1s to 5m",
            "studyroom.cache.availability-ttl=|availabilityTtl",
            "studyroom.cache.failure-backoff=50ms|failure-backoff must be whole milliseconds, from 100ms to 1m",
            "studyroom.cache.failure-backoff=2m|failure-backoff must be whole milliseconds, from 100ms to 1m",
            "studyroom.cache.failure-backoff=|failureBackoff"})
    void aSettingThatMakesNoSenseStopsTheApplicationFromStarting(String setting, String reason) {
        runner.withPropertyValues(setting).run(context -> {
            assertThat(context).hasFailed();
            assertThat(causes(context.getStartupFailure())).contains(reason);
        });
    }

    @Test
    void theDefaultsInApplicationYmlAreTheDocumentedOnes() throws IOException {
        List<PropertySource<?>> applicationYml = new YamlPropertySourceLoader()
                .load("application.yml", new ClassPathResource("application.yml"));

        new ApplicationContextRunner()
                .withConfiguration(UserConfigurations.of(CacheConfig.class))
                .withInitializer(context -> applicationYml.forEach(source -> context.getEnvironment().getPropertySources()
                        .addLast(source)))
                .run(context -> {
                    assertThat(context.getBean(CacheSettings.class))
                            .isEqualTo(new CacheSettings(false, Duration.ofSeconds(15), Duration.ofSeconds(1)));
                    assertThat(context.getEnvironment().getProperty("spring.data.redis.timeout")).isEqualTo("250ms");
                    assertThat(context.getEnvironment().getProperty("spring.data.redis.connect-timeout")).isEqualTo("500ms");
                    assertThat(context.getEnvironment().getProperty("management.health.redis.enabled", Boolean.class))
                            .as("a Redis outage never turns the application's health DOWN").isFalse();
                });
    }

    private static ClientOptions clientOptions(LettuceConnectionFactory factory) {
        return factory.getClientConfiguration().getClientOptions().orElseThrow();
    }

    private static String causes(Throwable failure) {
        StringBuilder messages = new StringBuilder();
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            messages.append(cause.getMessage()).append('\n');
        }
        return messages.toString();
    }
}

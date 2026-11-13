package com.studyroom.support;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.DockerImageName;

/**
 * Runs Redis in a throwaway Docker container for the cache tests and connects Spring to it through
 * {@link ServiceConnection}, as {@link TestcontainersConfiguration} does for PostgreSQL. Only the
 * cache tests import it: no other test needs Redis, and none starts it.
 *
 * <p>Spring manages the container as a bean: it starts with the application context and stops when
 * the context closes.
 */
@TestConfiguration(proxyBeanMethods = false)
public class RedisContainerConfiguration {

    /** The same image as {@code docker-compose.yml}, so tests run on the same Redis version. */
    public static final DockerImageName REDIS_IMAGE = DockerImageName.parse("redis:8.10.3-alpine");

    public static final int REDIS_PORT = 6379;

    /**
     * Creates an unstarted container configured like the development cache: nothing persisted. It has
     * no password: it's reachable only through the port Testcontainers maps, while the test runs.
     */
    @SuppressWarnings("resource")
    public static GenericContainer<?> newRedisContainer() {
        return new GenericContainer<>(REDIS_IMAGE)
                .withExposedPorts(REDIS_PORT)
                .withCommand("redis-server", "--save", "", "--appendonly", "no")
                .waitingFor(Wait.forLogMessage(".*Ready to accept connections.*\\n", 1));
    }

    @Bean
    @ServiceConnection(name = "redis")
    GenericContainer<?> redisContainer() {
        return newRedisContainer();
    }
}

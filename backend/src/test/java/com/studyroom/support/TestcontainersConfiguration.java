package com.studyroom.support;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * Runs PostgreSQL in a throwaway Docker container for tests and connects Spring to it through
 * {@link ServiceConnection}. Tests never touch the local development database.
 *
 * <p>Spring manages the container as a bean: it starts with the application context and stops
 * when the context closes. Test classes that share a context configuration share one container.
 */
@TestConfiguration(proxyBeanMethods = false)
public class TestcontainersConfiguration {

    /** The same image as {@code docker-compose.yml}, so tests run on the same PostgreSQL version. */
    public static final DockerImageName POSTGRES_IMAGE = DockerImageName.parse("postgres:18.6-alpine");

    /** The same initialization settings as {@code docker-compose.yml}. */
    public static final String POSTGRES_INITDB_ARGS =
            "--encoding=UTF8 --locale=C.UTF-8 --locale-provider=builtin --builtin-locale=C.UTF-8";

    /**
     * Creates an unstarted container configured like the development database. The caller owns
     * its lifecycle: Spring for the bean below, or the Testcontainers JUnit extension.
     */
    @SuppressWarnings("resource")
    public static PostgreSQLContainer newPostgresContainer() {
        return new PostgreSQLContainer(POSTGRES_IMAGE).withEnv("POSTGRES_INITDB_ARGS", POSTGRES_INITDB_ARGS);
    }

    @Bean
    @ServiceConnection
    PostgreSQLContainer postgresContainer() {
        return newPostgresContainer();
    }
}

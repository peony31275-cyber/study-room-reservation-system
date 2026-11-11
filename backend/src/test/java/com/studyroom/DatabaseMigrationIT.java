package com.studyroom;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import com.studyroom.support.PostgresJpaTest;
import com.studyroom.user.User;
import jakarta.persistence.EntityManagerFactory;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationInfo;
import org.flywaydb.core.api.MigrationState;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;

/** Flyway migrations and Hibernate schema validation against a real PostgreSQL 18 container. */
@PostgresJpaTest
class DatabaseMigrationIT {

    @Autowired
    private Flyway flyway;

    @Autowired
    private EntityManagerFactory entityManagerFactory;

    @Autowired
    private DataSource dataSource;

    @Value("${spring.jpa.hibernate.ddl-auto}")
    private String ddlAuto;

    private JdbcTemplate jdbc;

    @BeforeEach
    void createJdbcTemplate() {
        jdbc = new JdbcTemplate(dataSource);
    }

    @Test
    void flywayAppliedEveryMigrationAndNoneIsPending() {
        assertThat(flyway.info().pending()).isEmpty();
        assertThat(flyway.info().applied())
                .extracting(m -> m.getVersion().getVersion(), MigrationInfo::getDescription, MigrationInfo::getState)
                .containsExactly(tuple("1", "create app user", MigrationState.SUCCESS));
        assertThat(jdbc.queryForObject(
                        "SELECT count(*) FROM flyway_schema_history WHERE version = '1' AND success", Integer.class))
                .isEqualTo(1);
    }

    @Test
    void flywayCreatedTheAppUserTable() {
        assertThat(jdbc.queryForObject("SELECT to_regclass('app_user') IS NOT NULL", Boolean.class)).isTrue();
    }

    @Test
    void hibernateValidatesTheEntityMappingsAgainstTheMigratedSchema() {
        // With ddl-auto=validate, Hibernate compares every mapping with the real schema at startup
        // and refuses to start on a mismatch. This context started, so validation passed.
        assertThat(ddlAuto).isEqualTo("validate");
        assertThat(entityManagerFactory.getProperties()).containsEntry("hibernate.hbm2ddl.auto", "validate");
        assertThat(entityManagerFactory.getMetamodel().entity(User.class).getName()).isEqualTo("User");
    }

    @Test
    void testsRunOnAThrowawayPostgres18ContainerNotTheDevelopmentDatabase() {
        // Testcontainers names its database "test"; the development database is "studyroom".
        assertThat(jdbc.queryForObject("SELECT current_database()", String.class)).isEqualTo("test");
        assertThat(jdbc.queryForObject("SELECT current_setting('server_version_num')::int / 10000", Integer.class))
                .isEqualTo(18);
        assertThat(jdbc.queryForObject(
                        "SELECT datlocprovider::text || ' ' || datlocale FROM pg_database WHERE datname = current_database()",
                        String.class))
                .as("same locale settings as docker-compose.yml")
                .isEqualTo("b C.UTF-8");
    }
}

package com.studyroom;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import com.studyroom.room.Room;
import com.studyroom.room.Seat;
import com.studyroom.support.PostgresJpaTest;
import com.studyroom.user.User;
import jakarta.persistence.EntityManagerFactory;
import jakarta.persistence.metamodel.EntityType;
import java.util.Arrays;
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
                .containsExactly(
                        tuple("1", "create app user", MigrationState.SUCCESS),
                        tuple("2", "create room and seat", MigrationState.SUCCESS));
        assertThat(flyway.validateWithResult().validationSuccessful)
                .as("applied migrations match the files on the classpath")
                .isTrue();
    }

    @Test
    void theSchemaIsBuiltFromAnEmptyDatabaseInVersionOrder() {
        // The test container starts empty, so the history holds exactly the migrations, in order.
        assertThat(jdbc.queryForList(
                        "SELECT installed_rank || ': V' || version || ' success=' || success "
                                + "FROM flyway_schema_history ORDER BY installed_rank",
                        String.class))
                .containsExactly("1: V1 success=true", "2: V2 success=true");
    }

    @Test
    void v1IsUnchangedSinceItWasFirstApplied() {
        // 1880941491 is the checksum Flyway recorded for V1 when it was first applied (Phase 1, Step 3).
        // Applied migrations must never change; this test fails as soon as V1 is edited.
        MigrationInfo v1 = Arrays.stream(flyway.info().applied())
                .filter(migration -> migration.getVersion().getVersion().equals("1"))
                .findFirst()
                .orElseThrow();

        assertThat(v1.getScript()).isEqualTo("V1__create_app_user.sql");
        assertThat(v1.getChecksum()).isEqualTo(1880941491);
    }

    @Test
    void flywayCreatedTheApplicationTables() {
        assertThat(jdbc.queryForList("""
                        SELECT table_name FROM (VALUES ('app_user'), ('room'), ('seat'), ('room_amenity')) AS t(table_name)
                        WHERE to_regclass(table_name) IS NOT NULL
                        """, String.class))
                .containsExactly("app_user", "room", "seat", "room_amenity");
    }

    @Test
    void hibernateValidatesTheEntityMappingsAgainstTheMigratedSchema() {
        // With ddl-auto=validate, Hibernate compares every mapping with the real schema at startup
        // and refuses to start on a mismatch. This context started, so validation passed.
        assertThat(ddlAuto).isEqualTo("validate");
        assertThat(entityManagerFactory.getProperties()).containsEntry("hibernate.hbm2ddl.auto", "validate");
        assertThat(entityManagerFactory.getMetamodel().getEntities())
                .extracting(EntityType::getName)
                .contains(User.class.getSimpleName(), Room.class.getSimpleName(), Seat.class.getSimpleName());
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

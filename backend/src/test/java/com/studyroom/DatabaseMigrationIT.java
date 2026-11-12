package com.studyroom;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import com.studyroom.reservation.Reservation;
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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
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
                        tuple("2", "create room and seat", MigrationState.SUCCESS),
                        tuple("3", "create reservation", MigrationState.SUCCESS));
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
                .containsExactly("1: V1 success=true", "2: V2 success=true", "3: V3 success=true");
    }

    /**
     * Applied migrations must never change: each checksum below is the one Flyway recorded when the
     * migration was first applied to the development database (V1 in Phase 1, Step 3; V2 in Step 4;
     * V3 in Phase 2, Step 12). This test fails as soon as one of them is edited.
     */
    @ParameterizedTest(name = "V{0} is unchanged")
    @CsvSource({
            "1, V1__create_app_user.sql,      1880941491",
            "2, V2__create_room_and_seat.sql, 866080864",
            "3, V3__create_reservation.sql,   1890332250"})
    void appliedMigrationsAreUnchangedSinceTheyWereFirstApplied(String version, String script, int checksum) {
        MigrationInfo migration = Arrays.stream(flyway.info().applied())
                .filter(applied -> applied.getVersion().getVersion().equals(version))
                .findFirst()
                .orElseThrow();

        assertThat(migration.getScript()).isEqualTo(script);
        assertThat(migration.getChecksum()).isEqualTo(checksum);
    }

    @Test
    void flywayCreatedTheApplicationTables() {
        assertThat(jdbc.queryForList("""
                        SELECT table_name
                        FROM (VALUES (1, 'app_user'), (2, 'room'), (3, 'seat'), (4, 'room_amenity'), (5, 'reservation'))
                             AS t(position, table_name)
                        WHERE to_regclass(table_name) IS NOT NULL
                        ORDER BY position
                        """, String.class))
                .containsExactly("app_user", "room", "seat", "room_amenity", "reservation");
    }

    @Test
    void hibernateValidatesTheEntityMappingsAgainstTheMigratedSchema() {
        // With ddl-auto=validate, Hibernate compares every mapping with the real schema at startup
        // and refuses to start on a mismatch. This context started, so validation passed.
        assertThat(ddlAuto).isEqualTo("validate");
        assertThat(entityManagerFactory.getProperties()).containsEntry("hibernate.hbm2ddl.auto", "validate");
        assertThat(entityManagerFactory.getMetamodel().getEntities())
                .extracting(EntityType::getName)
                .contains(User.class.getSimpleName(), Room.class.getSimpleName(), Seat.class.getSimpleName(),
                        Reservation.class.getSimpleName());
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

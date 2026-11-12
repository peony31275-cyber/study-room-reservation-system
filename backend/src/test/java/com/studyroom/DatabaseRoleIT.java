package com.studyroom;

import static com.studyroom.support.PostgresError.INSUFFICIENT_PRIVILEGE;
import static com.studyroom.support.PostgresError.assertRejected;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import com.studyroom.support.PostgresError;
import com.studyroom.support.TestcontainersConfiguration;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.output.MigrateResult;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.Container.ExecResult;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.MountableFile;

/**
 * Verifies {@code infra/postgres/initdb/10-create-app-role.sql}, the script that creates the
 * non-superuser role the application connects as.
 *
 * <p>A fresh container runs the script during initialization, exactly as the development database
 * does on an empty volume. Then every Flyway migration runs as that role, which proves its
 * privileges are sufficient, and that it holds nothing more than it needs.
 */
@Testcontainers
class DatabaseRoleIT {

    private static final String APP_ROLE = "studyroom_app";
    private static final String APP_PASSWORD = "test-only-app-password";
    private static final String SCRIPT_IN_CONTAINER = "/docker-entrypoint-initdb.d/10-create-app-role.sql";

    @Container
    private static final PostgreSQLContainer POSTGRES = TestcontainersConfiguration.newPostgresContainer()
            .withEnv("STUDYROOM_DB_USERNAME", APP_ROLE)
            .withEnv("STUDYROOM_DB_PASSWORD", APP_PASSWORD)
            .withCopyFileToContainer(MountableFile.forHostPath(roleScript()), SCRIPT_IN_CONTAINER);

    private static MigrateResult migrationAsAppRole;

    @BeforeAll
    static void runAllMigrationsAsTheApplicationRole() {
        migrationAsAppRole = Flyway.configure()
                .dataSource(POSTGRES.getJdbcUrl(), APP_ROLE, APP_PASSWORD)
                .locations("classpath:db/migration")
                .load()
                .migrate();
    }

    @Test
    void createsALoginRoleWithoutAdministrativeAttributes() {
        Map<String, Object> role = superuser().queryForMap("""
                SELECT rolcanlogin, rolsuper, rolcreatedb, rolcreaterole, rolreplication, rolbypassrls
                FROM pg_roles WHERE rolname = ?
                """, APP_ROLE);

        assertThat(role).containsExactlyInAnyOrderEntriesOf(Map.of(
                "rolcanlogin", true,
                "rolsuper", false,
                "rolcreatedb", false,
                "rolcreaterole", false,
                "rolreplication", false,
                "rolbypassrls", false));
    }

    @Test
    void applicationRoleLogsInWithItsPasswordOverTcp() {
        assertThat(appRole().queryForObject("SELECT current_user", String.class)).isEqualTo(APP_ROLE);
    }

    @Test
    void applicationRoleRanEveryMigrationAndOwnsTheResultingTables() {
        assertThat(migrationAsAppRole.success).isTrue();
        assertThat(migrationAsAppRole.migrationsExecuted).isPositive();
        assertThat(superuser().queryForList(
                        "SELECT DISTINCT tableowner FROM pg_tables WHERE schemaname = 'public'", String.class))
                .containsExactly(APP_ROLE);
    }

    @Test
    void applicationRoleInstalledTheTrustedExtensionThatTheReservationConstraintsNeed() {
        // V3 creates btree_gist for the reservation exclusion constraints. The migrations ran as the
        // application role, and the extension belongs to whoever created it: so the role installed it
        // itself, without a superuser, as it will on the development database.
        assertThat(superuser().queryForObject(
                        "SELECT extowner::regrole::text FROM pg_extension WHERE extname = 'btree_gist'", String.class))
                .isEqualTo(APP_ROLE);
        assertThat(superuser().queryForList("""
                        SELECT conname FROM pg_constraint
                        WHERE conrelid = 'reservation'::regclass AND contype = 'x'
                        ORDER BY conname
                        """, String.class))
                .containsExactly("reservation_seat_no_overlap", "reservation_user_no_overlap");
    }

    @Test
    void applicationRoleCannotCreateAnExtensionThatIsNotTrusted() throws SQLException {
        // Trusted extensions, such as btree_gist, are the only ones a non-superuser can create; dblink
        // isn't one. Rolled back, so nothing is left behind even if the check failed.
        try (Connection connection = DriverManager.getConnection(POSTGRES.getJdbcUrl(), APP_ROLE, APP_PASSWORD)) {
            connection.setAutoCommit(false);
            try (Statement statement = connection.createStatement()) {
                Throwable thrown = catchThrowable(() -> statement.execute("CREATE EXTENSION dblink"));
                assertThat(PostgresError.of(thrown).sqlState()).isEqualTo(INSUFFICIENT_PRIVILEGE);
            } finally {
                connection.rollback();
            }
        }
        assertThat(superuser().queryForObject("SELECT count(*) FROM pg_extension WHERE extname = 'dblink'", Integer.class))
                .isZero();
    }

    @Test
    void applicationRoleCannotCreateRolesOrDatabases() {
        assertRejected(() -> appRole().execute("CREATE ROLE intruder LOGIN"), INSUFFICIENT_PRIVILEGE);
        assertRejected(() -> appRole().execute("CREATE DATABASE intruder"), INSUFFICIENT_PRIVILEGE);
    }

    @Test
    void onlyTheApplicationRoleMayConnect() {
        JdbcTemplate admin = superuser();
        admin.execute("CREATE ROLE connect_probe NOLOGIN");
        try {
            assertThat(admin.queryForObject(
                            "SELECT has_database_privilege('connect_probe', current_database(), 'CONNECT')", Boolean.class))
                    .as("PUBLIC's default CONNECT privilege was revoked")
                    .isFalse();
            assertThat(admin.queryForObject(
                            "SELECT has_database_privilege(?, current_database(), 'CONNECT')", Boolean.class, APP_ROLE))
                    .isTrue();
        } finally {
            admin.execute("DROP ROLE connect_probe");
        }
    }

    @Test
    void scriptIsIdempotent() throws Exception {
        for (int run = 1; run <= 2; run++) {
            ExecResult result = POSTGRES.execInContainer("psql", "-v", "ON_ERROR_STOP=1",
                    "-U", POSTGRES.getUsername(), "-d", POSTGRES.getDatabaseName(), "-f", SCRIPT_IN_CONTAINER);
            assertThat(result.getExitCode()).as("re-run %d failed: %s", run, result.getStderr()).isZero();
        }

        assertThat(superuser().queryForObject("SELECT count(*) FROM pg_roles WHERE rolname = ?", Integer.class, APP_ROLE))
                .isEqualTo(1);
        assertThat(appRole().queryForObject("SELECT current_user", String.class)).isEqualTo(APP_ROLE);
    }

    private static JdbcTemplate superuser() {
        return connectAs(POSTGRES.getUsername(), POSTGRES.getPassword());
    }

    private static JdbcTemplate appRole() {
        return connectAs(APP_ROLE, APP_PASSWORD);
    }

    private static JdbcTemplate connectAs(String user, String password) {
        return new JdbcTemplate(new DriverManagerDataSource(POSTGRES.getJdbcUrl(), user, password));
    }

    /** Maven runs tests from backend/; IDEs often run them from the repository root. */
    private static Path roleScript() {
        for (Path candidate : List.of(
                Path.of("..", "infra", "postgres", "initdb", "10-create-app-role.sql"),
                Path.of("infra", "postgres", "initdb", "10-create-app-role.sql"))) {
            if (Files.isRegularFile(candidate)) {
                return candidate.toAbsolutePath().normalize();
            }
        }
        throw new IllegalStateException(
                "Cannot find infra/postgres/initdb/10-create-app-role.sql from " + Path.of("").toAbsolutePath());
    }
}

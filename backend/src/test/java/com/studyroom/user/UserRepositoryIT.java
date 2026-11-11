package com.studyroom.user;

import static com.studyroom.support.PostgresError.UNIQUE_VIOLATION;
import static com.studyroom.support.PostgresError.assertRejected;
import static com.studyroom.support.TestClockConfiguration.START;
import static org.assertj.core.api.Assertions.assertThat;

import com.studyroom.support.MutableClock;
import com.studyroom.support.PostgresJpaTest;
import jakarta.persistence.EntityManager;
import java.time.Duration;
import java.time.OffsetDateTime;
import javax.sql.DataSource;
import org.hibernate.Session;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * {@link UserRepository} against real PostgreSQL.
 *
 * <p>Every write is flushed, so the SQL actually runs inside the test transaction and PostgreSQL
 * errors surface in the test. The persistence context is cleared before reads, so values come
 * from the database rather than from Hibernate's first-level cache.
 */
@PostgresJpaTest
class UserRepositoryIT {

    @Autowired
    private UserRepository users;

    @Autowired
    private EntityManager entityManager;

    @Autowired
    private MutableClock clock;

    @Autowired
    private DataSource dataSource;

    private JdbcTemplate jdbc;

    @BeforeEach
    void setUp() {
        clock.setInstant(START);
        jdbc = new JdbcTemplate(dataSource);
    }

    @Test
    void savesAStudent() {
        User saved = users.saveAndFlush(new User("student@example.com", "hash-1", "Sam Student", Role.STUDENT));

        assertThat(saved.getId()).isNotNull();
        assertThat(storedRole(saved.getId())).isEqualTo("STUDENT");
    }

    @Test
    void savesAnAdmin() {
        User saved = users.saveAndFlush(new User("admin@example.com", "hash-2", "Ada Admin", Role.ADMIN));

        assertThat(saved.getId()).isNotNull();
        assertThat(storedRole(saved.getId())).isEqualTo("ADMIN");
    }

    @Test
    void findsASavedUserById() {
        Long id = users.saveAndFlush(new User("dana@example.com", "hash-dana", "Dana Doe", Role.STUDENT)).getId();
        entityManager.clear();

        User found = users.findById(id).orElseThrow();

        assertThat(found.getId()).isEqualTo(id);
        assertThat(found.getEmail()).isEqualTo("dana@example.com");
        assertThat(found.getFullName()).isEqualTo("Dana Doe");
        assertThat(found.getRole()).isEqualTo(Role.STUDENT);
        assertThat(found.isEnabled()).isTrue();
        assertThat(found.passwordHash()).isEqualTo("hash-dana");
    }

    @Test
    void findsASavedUserByNormalizedEmail() {
        users.saveAndFlush(new User("Erin.Example@Example.COM", "hash", "Erin", Role.STUDENT));
        entityManager.clear();

        assertThat(users.findByEmail(User.normalizeEmail("  ERIN.example@EXAMPLE.com ")))
                .hasValueSatisfying(user -> assertThat(user.getEmail()).isEqualTo("erin.example@example.com"));
        assertThat(users.existsByEmail("erin.example@example.com")).isTrue();
        assertThat(users.existsByEmail("nobody@example.com")).isFalse();
        assertThat(users.findByEmail("nobody@example.com")).isEmpty();
    }

    @Test
    void rejectsADuplicateEmail() {
        users.saveAndFlush(new User("frank@example.com", "hash-1", "Frank One", Role.STUDENT));

        var error = assertRejected(
                () -> users.saveAndFlush(new User("frank@example.com", "hash-2", "Frank Two", Role.STUDENT)),
                UNIQUE_VIOLATION);

        assertThat(error.constraint()).isEqualTo("app_user_email_unique");
    }

    @Test
    void rejectsAnEmailThatDiffersOnlyInCapitalization() {
        users.saveAndFlush(new User("grace@example.com", "hash-1", "Grace", Role.STUDENT));

        // The entity normalizes the address, so PostgreSQL sees an exact duplicate.
        var error = assertRejected(
                () -> users.saveAndFlush(new User("GRACE@Example.COM", "hash-2", "Grace Again", Role.ADMIN)),
                UNIQUE_VIOLATION);

        assertThat(error.constraint()).isEqualTo("app_user_email_unique");
    }

    @Test
    void persistsAuditTimestampsFromTheApplicationClock() {
        Long id = users.saveAndFlush(new User("henry@example.com", "hash", "Henry", Role.STUDENT)).getId();
        entityManager.clear();

        User reloaded = users.findById(id).orElseThrow();

        assertThat(reloaded.getCreatedAt()).isEqualTo(START);
        assertThat(reloaded.getUpdatedAt()).isEqualTo(START);
        assertThat(jdbc.queryForObject("SELECT created_at FROM app_user WHERE id = ?", OffsetDateTime.class, id).toInstant())
                .isEqualTo(START);
    }

    @Test
    void modificationAdvancesUpdatedAtAndKeepsCreatedAt() {
        Long id = users.saveAndFlush(new User("ivy@example.com", "hash", "Ivy", Role.STUDENT)).getId();
        clock.advanceBy(Duration.ofMinutes(90));

        users.findById(id).orElseThrow().changeFullName("Ivy Updated");
        users.flush();
        entityManager.clear();

        User reloaded = users.findById(id).orElseThrow();
        assertThat(reloaded.getFullName()).isEqualTo("Ivy Updated");
        assertThat(reloaded.getCreatedAt()).isEqualTo(START);
        assertThat(reloaded.getUpdatedAt()).isEqualTo(START.plus(Duration.ofMinutes(90)));
    }

    @Test
    void timestampsAreInstantsWhateverTheSessionTimeZone() {
        Long id = users.saveAndFlush(new User("jack@example.com", "hash", "Jack", Role.STUDENT)).getId();

        jdbc.execute("SET LOCAL TIME ZONE 'America/New_York'");

        // The same instant is displayed in the session's zone, but it is still the same instant.
        assertThat(jdbc.queryForObject(
                        "SELECT to_char(created_at, 'YYYY-MM-DD HH24:MI:SS.US TZH') FROM app_user WHERE id = ?",
                        String.class, id))
                .isEqualTo("2026-11-10 10:30:00.123456 -05");
        assertThat(jdbc.queryForObject(
                        "SELECT created_at = TIMESTAMPTZ '2026-11-10 15:30:00.123456+00' FROM app_user WHERE id = ?",
                        Boolean.class, id))
                .isTrue();
        entityManager.clear();
        assertThat(users.findById(id).orElseThrow().getCreatedAt()).isEqualTo(START);
    }

    // ---- The status read by authorization ----

    @Test
    void readsAnAccountsStatusWithoutLoadingTheEntity() {
        Long id = users.saveAndFlush(new User("kim@example.com", "hash-kim", "Kim", Role.ADMIN)).getId();
        entityManager.clear();

        assertThat(users.findStatusById(id)).contains(new AccountStatus(id, Role.ADMIN, true));
        // Only the three columns were read; no User, and so no password hash, entered the session.
        assertThat(entityManager.unwrap(Session.class).getStatistics().getEntityCount()).isZero();
    }

    @Test
    void theStatusIsReadFromTheCurrentRow() {
        User disabled = new User("lee@example.com", "hash-lee", "Lee", Role.STUDENT);
        disabled.disable();
        Long id = users.saveAndFlush(disabled).getId();
        // Changed behind JPA's back, as an administrator might.
        jdbc.update("UPDATE app_user SET role = 'ADMIN' WHERE id = ?", id);
        entityManager.clear();

        assertThat(users.findStatusById(id)).contains(new AccountStatus(id, Role.ADMIN, false));
    }

    @Test
    void anUnknownIdHasNoStatus() {
        assertThat(users.findStatusById(Long.MAX_VALUE)).isEmpty();
    }

    private String storedRole(Long id) {
        return jdbc.queryForObject("SELECT role FROM app_user WHERE id = ?", String.class, id);
    }
}

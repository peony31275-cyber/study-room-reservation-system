package com.studyroom.user;

import java.util.Locale;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.boot.test.context.TestComponent;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;

/**
 * Controlled account fixtures for integration tests. Each call commits a new account with a unique
 * email and a BCrypt hash of {@link #PASSWORD}, so tests never depend on each other or on demo
 * data. Register it with {@code @Import(TestUsers.class)}.
 *
 * <p>It lives in the user module's package because it saves through the package-private
 * {@link UserRepository}, which production code outside the module can't reach.
 *
 * <p>{@link #disable}, {@link #enable}, {@link #changeRole} and {@link #delete} change a committed
 * account behind the back of any token issued for it. They write the row with plain SQL, as an
 * administrator or a migration would, so the change is visible only in the database.
 */
@TestComponent
public class TestUsers {

    /** The plain-text password of every fixture account. */
    public static final String PASSWORD = "Fixture-Passw0rd!";

    private static final AtomicInteger SEQUENCE = new AtomicInteger();

    private final UserRepository users;
    private final JdbcTemplate jdbc;
    /** BCrypt is slow on purpose, so every account of this context shares one hash of the password. */
    private final String passwordHash;

    TestUsers(UserRepository users, PasswordEncoder passwordEncoder, JdbcTemplate jdbc) {
        this.users = users;
        this.jdbc = jdbc;
        this.passwordHash = passwordEncoder.encode(PASSWORD);
    }

    public TestUser student() {
        return create(Role.STUDENT, true);
    }

    public TestUser admin() {
        return create(Role.ADMIN, true);
    }

    /** An enabled account with this role. */
    public TestUser withRole(Role role) {
        return create(role, true);
    }

    public TestUser disabledStudent() {
        return create(Role.STUDENT, false);
    }

    // ---- Changing committed accounts in the database ----

    public void disable(TestUser user) {
        update("UPDATE app_user SET enabled = FALSE WHERE id = ?", user.id());
    }

    public void enable(TestUser user) {
        update("UPDATE app_user SET enabled = TRUE WHERE id = ?", user.id());
    }

    /** Changes the stored role; returns the fixture with its new role. */
    public TestUser changeRole(TestUser user, Role newRole) {
        update("UPDATE app_user SET role = ? WHERE id = ?", newRole.name(), user.id());
        return new TestUser(user.id(), user.email(), user.password(), newRole);
    }

    public void delete(TestUser user) {
        update("DELETE FROM app_user WHERE id = ?", user.id());
    }

    private TestUser create(Role role, boolean enabled) {
        String email = role.name().toLowerCase(Locale.ROOT) + "-" + SEQUENCE.incrementAndGet() + "@example.com";
        User user = new User(email, passwordHash, "Fixture " + role.name(), role);
        if (!enabled) {
            user.disable();
        }
        User saved = users.save(user);
        return new TestUser(saved.getId(), saved.getEmail(), PASSWORD, role);
    }

    private void update(String sql, Object... arguments) {
        int rows = jdbc.update(sql, arguments);
        if (rows != 1) {
            throw new IllegalStateException("Expected to change exactly one app_user row, changed " + rows);
        }
    }

    /** A committed fixture account and its plain-text password. */
    public record TestUser(long id, String email, String password, Role role) {
    }
}

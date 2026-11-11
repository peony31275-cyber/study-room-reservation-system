package com.studyroom.user;

import java.util.Locale;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.boot.test.context.TestComponent;
import org.springframework.security.crypto.password.PasswordEncoder;

/**
 * Controlled account fixtures for integration tests. Each call commits a new account with a unique
 * email and the BCrypt hash of {@link #PASSWORD}, so tests never depend on each other or on demo
 * data. Register it with {@code @Import(TestUsers.class)}.
 *
 * <p>It lives in the user module's package because it saves through the package-private
 * {@link UserRepository}, which production code outside the module can't reach.
 */
@TestComponent
public class TestUsers {

    /** The plain-text password of every fixture account. */
    public static final String PASSWORD = "Fixture-Passw0rd!";

    private static final AtomicInteger SEQUENCE = new AtomicInteger();

    private final UserRepository users;
    private final PasswordEncoder passwordEncoder;

    TestUsers(UserRepository users, PasswordEncoder passwordEncoder) {
        this.users = users;
        this.passwordEncoder = passwordEncoder;
    }

    public TestUser student() {
        return create(Role.STUDENT, true);
    }

    public TestUser admin() {
        return create(Role.ADMIN, true);
    }

    public TestUser disabledStudent() {
        return create(Role.STUDENT, false);
    }

    private TestUser create(Role role, boolean enabled) {
        String email = role.name().toLowerCase(Locale.ROOT) + "-" + SEQUENCE.incrementAndGet() + "@example.com";
        User user = new User(email, passwordEncoder.encode(PASSWORD), "Fixture " + role.name(), role);
        if (!enabled) {
            user.disable();
        }
        User saved = users.save(user);
        return new TestUser(saved.getId(), saved.getEmail(), PASSWORD, role);
    }

    /** A committed fixture account and its plain-text password. */
    public record TestUser(long id, String email, String password, Role role) {
    }
}

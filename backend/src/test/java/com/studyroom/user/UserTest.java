package com.studyroom.user;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

/** Unit tests for the {@link User} entity's own rules; no database involved. */
class UserTest {

    @Test
    void normalizesEmailByTrimmingAndLowerCasing() {
        assertThat(User.normalizeEmail("  Alice.Smith@Example.COM \t")).isEqualTo("alice.smith@example.com");
    }

    @Test
    void newUserHasNormalizedEmailTrimmedNameAndIsEnabled() {
        User user = new User(" Bob@Example.com ", "hash", "  Bob Builder ", Role.STUDENT);

        assertThat(user.getEmail()).isEqualTo("bob@example.com");
        assertThat(user.getFullName()).isEqualTo("Bob Builder");
        assertThat(user.getRole()).isEqualTo(Role.STUDENT);
        assertThat(user.isEnabled()).isTrue();
        assertThat(user.getId()).as("assigned by the database on insert").isNull();
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"   ", "\t"})
    void rejectsBlankEmail(String email) {
        assertThatIllegalArgumentException()
                .isThrownBy(() -> new User(email, "hash", "Name", Role.STUDENT))
                .withMessageContaining("email");
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"   "})
    void rejectsBlankPasswordHash(String passwordHash) {
        assertThatIllegalArgumentException()
                .isThrownBy(() -> new User("a@example.com", passwordHash, "Name", Role.STUDENT))
                .withMessageContaining("passwordHash");
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"   "})
    void rejectsBlankFullName(String fullName) {
        assertThatIllegalArgumentException()
                .isThrownBy(() -> new User("a@example.com", "hash", fullName, Role.STUDENT))
                .withMessageContaining("fullName");
    }

    @Test
    void rejectsMissingRole() {
        assertThatNullPointerException()
                .isThrownBy(() -> new User("a@example.com", "hash", "Name", null))
                .withMessageContaining("role");
    }

    @Test
    void toStringNeverRevealsThePasswordHashOrEmail() {
        User user = new User("carol@example.com", "$2a$10$secret-hash-value", "Carol", Role.ADMIN);

        assertThat(user.toString())
                .doesNotContain("secret-hash-value")
                .doesNotContain("carol@example.com")
                .contains("ADMIN");
    }

    @Test
    void canBeDisabledAndEnabledAgain() {
        User user = new User("dave@example.com", "hash", "Dave", Role.STUDENT);

        user.disable();
        assertThat(user.isEnabled()).isFalse();

        user.enable();
        assertThat(user.isEnabled()).isTrue();
    }

    @Test
    void changeFullNameTrimsAndRejectsBlankNames() {
        User user = new User("erin@example.com", "hash", "Erin", Role.STUDENT);

        user.changeFullName("  Erin Example  ");
        assertThat(user.getFullName()).isEqualTo("Erin Example");

        assertThatIllegalArgumentException().isThrownBy(() -> user.changeFullName(" "));
    }
}

package com.studyroom.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.studyroom.user.Role;
import com.studyroom.user.UserAccount;
import com.studyroom.user.UserService;
import java.lang.reflect.RecordComponent;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;

/**
 * Registration: the password is hashed with the shared BCrypt encoder, exactly as sent, before
 * anything is stored; the user module only ever receives the hash.
 */
class RegistrationServiceTest {

    private static final String EMAIL = "student@example.com";
    private static final String PASSWORD = "ExamplePassword123";
    private static final String NAME = "Test Student";
    private static final UserAccount CREATED = new UserAccount(7, EMAIL, NAME, Role.STUDENT);

    /** Cost 4, the minimum, keeps the test fast. Production uses the default cost. */
    private final PasswordEncoder passwordEncoder = spy(new BCryptPasswordEncoder(4));
    private final UserService users = mock(UserService.class);
    private final RegistrationService registrations = new RegistrationService(users, passwordEncoder);

    @BeforeEach
    void accountsCanBeCreated() {
        when(users.registerStudent(anyString(), anyString(), anyString())).thenReturn(CREATED);
    }

    @Test
    void thePasswordIsStoredOnlyAsABcryptHash() {
        assertThat(registrations.register(EMAIL, PASSWORD, NAME)).isEqualTo(CREATED);

        String hash = storedHash();
        assertThat(hash).startsWith("$2a$").hasSize(60).doesNotContain(PASSWORD);
        // The same encoder verifies passwords at login.
        assertThat(passwordEncoder.matches(PASSWORD, hash)).isTrue();
        assertThat(passwordEncoder.matches("examplepassword123", hash)).isFalse();
    }

    @Test
    void thePasswordIsHashedBeforeTheAccountIsCreated() {
        registrations.register(EMAIL, PASSWORD, NAME);

        InOrder order = inOrder(passwordEncoder, users);
        order.verify(passwordEncoder).encode(PASSWORD);
        order.verify(users).registerStudent(eq(EMAIL), anyString(), eq(NAME));
    }

    @Test
    void thePasswordIsHashedExactlyAsSent() {
        String sent = "  Café pass  ";   // surrounding spaces, and é as one code point

        registrations.register(EMAIL, sent, NAME);

        verify(passwordEncoder).encode(sent);
        String hash = storedHash();
        assertThat(passwordEncoder.matches(sent, hash)).isTrue();
        assertThat(passwordEncoder.matches(sent.strip(), hash)).as("not trimmed").isFalse();
        assertThat(passwordEncoder.matches("  Café pass  ", hash)).as("not normalized").isFalse();
    }

    @Test
    void aDuplicateEmailIsLeftToTheCentralTranslation() {
        DataIntegrityViolationException duplicate = new DataIntegrityViolationException("duplicate key");
        when(users.registerStudent(anyString(), anyString(), anyString())).thenThrow(duplicate);

        assertThatThrownBy(() -> registrations.register(EMAIL, PASSWORD, NAME)).isSameAs(duplicate);
    }

    @ParameterizedTest(name = "case {index}")
    @NullSource
    @ValueSource(strings = {"", "        ", "Short-7", "Password\uD800", "Pass\tword"})
    void aPasswordThatBreaksTheRulesIsNeitherHashedNorStored(String password) {
        assertThatThrownBy(() -> registrations.register(EMAIL, password, NAME))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("The password doesn't meet the password rules");

        verifyNoInteractions(passwordEncoder, users);
    }

    @Test
    void theResponseHasNoRoomForCredentials() {
        assertThat(RegistrationResponse.class.getRecordComponents())
                .extracting(RecordComponent::getName)
                .containsExactly("id", "email", "fullName", "role");
        assertThat(RegistrationResponse.of(CREATED))
                .isEqualTo(new RegistrationResponse(7, EMAIL, NAME, Role.STUDENT));
    }

    private String storedHash() {
        ArgumentCaptor<String> hash = ArgumentCaptor.forClass(String.class);
        verify(users).registerStudent(eq(EMAIL), hash.capture(), any());
        return hash.getValue();
    }
}

package com.studyroom.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.studyroom.common.error.ApplicationException;
import com.studyroom.common.error.ErrorCode;
import com.studyroom.security.AccessToken;
import com.studyroom.security.TokenService;
import com.studyroom.user.Role;
import com.studyroom.user.UserCredentials;
import com.studyroom.user.UserService;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;

/**
 * Login rules: the right password gets a token for the stored account; every failure looks the
 * same and costs the same BCrypt work.
 */
class AuthServiceTest {

    private static final String EMAIL = "student@example.com";
    private static final String PASSWORD = "correct horse battery staple";

    /** Cost 4, the minimum, keeps the test fast. Production uses the default cost. */
    private final PasswordEncoder passwordEncoder = spy(new BCryptPasswordEncoder(4));
    private final UserService users = mock(UserService.class);
    private final TokenService tokens = mock(TokenService.class);
    private final AuthService authService = new AuthService(users, passwordEncoder, tokens);

    private final AccessToken issuedToken = new AccessToken("header.payload.signature",
            Instant.parse("2026-11-10T15:30:00Z"), Instant.parse("2026-11-10T16:30:00Z"));

    @BeforeEach
    void noAccountsByDefault() {
        when(users.findCredentials(anyString())).thenReturn(Optional.empty());
    }

    // ---- Successful login ----

    @Test
    void theRightPasswordGetsATokenForTheStoredIdAndRole() {
        account(42, Role.ADMIN, PASSWORD, true);
        when(tokens.issue(42, Role.ADMIN)).thenReturn(issuedToken);

        assertThat(authService.login(EMAIL, PASSWORD)).isSameAs(issuedToken);
    }

    @Test
    void aPasswordOfExactly72BytesIsChecked() {
        String longestPossible = "p".repeat(72);
        account(42, Role.STUDENT, longestPossible, true);
        when(tokens.issue(42, Role.STUDENT)).thenReturn(issuedToken);

        assertThat(authService.login(EMAIL, longestPossible)).isSameAs(issuedToken);
    }

    // ---- Rejected logins ----

    @Test
    void aWrongPasswordIsRejected() {
        account(42, Role.STUDENT, PASSWORD, true);

        assertRejected(() -> authService.login(EMAIL, "wrong password"));
    }

    @Test
    void anUnknownEmailIsRejectedAfterTheSameBCryptWork() {
        assertRejected(() -> authService.login("nobody@example.com", PASSWORD));

        // Spring Security compared the password with a dummy hash, so the answer takes as long as
        // for an existing account.
        verify(passwordEncoder).matches(eq(PASSWORD), anyString());
    }

    @Test
    void aDisabledAccountIsRejectedEvenWithTheRightPassword() {
        String hash = account(42, Role.STUDENT, PASSWORD, false);

        assertRejected(() -> authService.login(EMAIL, PASSWORD));

        // The password is still checked, so a disabled account answers as slowly as any other.
        verify(passwordEncoder).matches(PASSWORD, hash);
    }

    @Test
    void everyRejectionLooksTheSame() {
        account(42, Role.STUDENT, PASSWORD, true);
        Throwable wrongPassword = catchThrowable(() -> authService.login(EMAIL, "wrong password"));
        Throwable unknownEmail = catchThrowable(() -> authService.login("nobody@example.com", PASSWORD));
        account(42, Role.STUDENT, PASSWORD, false);
        Throwable disabled = catchThrowable(() -> authService.login(EMAIL, PASSWORD));

        assertThat(List.of(wrongPassword, unknownEmail, disabled)).allSatisfy(rejection -> {
            assertThat(rejection).isExactlyInstanceOf(InvalidCredentialsException.class)
                    .hasMessage(InvalidCredentialsException.DETAIL);
            assertThat(((ApplicationException) rejection).getErrorCode()).isEqualTo(ErrorCode.INVALID_CREDENTIALS);
        });
        verify(tokens, never()).issue(any(Long.class), any());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "73-bytes-aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
            // Only 25 characters, but 75 bytes in UTF-8 (3 bytes each): BCrypt's limit counts bytes.
            "二十五个汉字的密码二十五个汉字的密码二十五个汉字码"})
    void aPasswordLongerThan72BytesIsRejectedWithoutALookup(String password) {
        assertThat(password.getBytes(StandardCharsets.UTF_8).length).isGreaterThan(72);

        assertRejected(() -> authService.login(EMAIL, password));

        verify(users, never()).findCredentials(anyString());
        verify(passwordEncoder, never()).matches(any(), any());
    }

    @ParameterizedTest(name = "case {index}")
    @ValueSource(strings = {"Password\uD800", "\uDC00Password"})
    void aPasswordThatIsNotValidUnicodeIsRejectedWithoutALookup(String password) {
        // Java would encode the unpaired surrogate as "?", so BCrypt would compare other bytes than
        // those sent. Registration never accepts such a password, so it can't be anyone's.
        assertRejected(() -> authService.login(EMAIL, password));

        verify(users, never()).findCredentials(anyString());
        verify(passwordEncoder, never()).matches(any(), any());
    }

    // ---- Server errors stay server errors ----

    @Test
    void aFailedAccountLookupIsAServerErrorNotARejectedLogin() {
        DataAccessResourceFailureException databaseDown = new DataAccessResourceFailureException("database down");
        when(users.findCredentials(EMAIL)).thenThrow(databaseDown);

        Throwable thrown = catchThrowable(() -> authService.login(EMAIL, PASSWORD));

        assertThat(thrown).isInstanceOf(IllegalStateException.class).hasCause(databaseDown);
        // No Spring Security exception in the chain: it would turn the outage into a 401.
        for (Throwable cause = thrown; cause != null; cause = cause.getCause()) {
            assertThat(cause).isNotInstanceOf(AuthenticationException.class);
        }
    }

    /** Stores an account for {@link #EMAIL} and returns its hash. */
    private String account(long id, Role role, String password, boolean enabled) {
        String hash = new BCryptPasswordEncoder(4).encode(password);
        when(users.findCredentials(EMAIL)).thenReturn(Optional.of(new UserCredentials(id, EMAIL, hash, role, enabled)));
        return hash;
    }

    private static void assertRejected(ThrowingCallable login) {
        assertThatThrownBy(login)
                .isExactlyInstanceOf(InvalidCredentialsException.class)
                .hasMessage(InvalidCredentialsException.DETAIL);
    }
}

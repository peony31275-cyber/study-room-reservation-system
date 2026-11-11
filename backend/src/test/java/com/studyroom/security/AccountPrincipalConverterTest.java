package com.studyroom.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import com.studyroom.user.AccountStatus;
import com.studyroom.user.Role;
import com.studyroom.user.UserService;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.security.authentication.AbstractAuthenticationToken;
import org.springframework.security.authentication.InternalAuthenticationServiceException;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.FactorGrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.BearerTokenErrorCodes;
import org.springframework.security.oauth2.server.resource.InvalidBearerTokenException;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationConverter;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.transaction.CannotCreateTransactionException;

/**
 * Building the authentication of a validated token, as {@link SecurityConfig} configures it: what a
 * request may do depends only on the account as the database holds it now, never on the token's
 * {@code role} claim.
 */
class AccountPrincipalConverterTest {

    private static final long USER_ID = 42;
    private static final Instant ISSUED_AT = Instant.parse("2026-11-10T15:30:00Z");

    private final UserService users = mock(UserService.class);
    private final JwtAuthenticationConverter converter =
            SecurityConfig.jwtAuthenticationConverter(new AccountPrincipalConverter(users));

    // ---- The role in force is the stored one ----

    @Test
    void anEnabledAccountIsAuthenticatedWithItsStoredRole() {
        storedAccount(Role.STUDENT, true);

        AbstractAuthenticationToken authentication = converter.convert(token(Role.STUDENT));

        assertThat(authentication).isInstanceOf(JwtAuthenticationToken.class);
        assertThat(authentication.isAuthenticated()).isTrue();
        assertThat(authentication.getName()).isEqualTo("42");
        assertThat(authorities(authentication)).containsExactlyInAnyOrder("ROLE_STUDENT", FactorGrantedAuthority.BEARER_AUTHORITY);
        assertThat(CurrentUser.from(authentication)).contains(new CurrentUser(USER_ID, Role.STUDENT));
    }

    @Test
    void anOutdatedAdminClaimGrantsNothing() {
        // Issued while the account was an administrator; it has been demoted since.
        storedAccount(Role.STUDENT, true);

        AbstractAuthenticationToken authentication = converter.convert(token(Role.ADMIN));

        assertThat(authorities(authentication)).contains("ROLE_STUDENT").doesNotContain("ROLE_ADMIN");
        assertThat(CurrentUser.from(authentication)).contains(new CurrentUser(USER_ID, Role.STUDENT));
    }

    @Test
    void aPromotionAppliesToATokenIssuedBeforeIt() {
        storedAccount(Role.ADMIN, true);

        AbstractAuthenticationToken authentication = converter.convert(token(Role.STUDENT));

        assertThat(authorities(authentication)).contains("ROLE_ADMIN").doesNotContain("ROLE_STUDENT");
        assertThat(CurrentUser.from(authentication)).contains(new CurrentUser(USER_ID, Role.ADMIN));
    }

    @Test
    void theAccountIsLookedUpOnceByTheTokensSubject() {
        storedAccount(Role.STUDENT, true);

        converter.convert(token(Role.STUDENT));

        verify(users).findAccountStatus(USER_ID);
        verifyNoMoreInteractions(users);
    }

    @Test
    void theTokensClaimsAreNotExposedAsPrincipalAttributes() {
        storedAccount(Role.STUDENT, true);

        AbstractAuthenticationToken authentication = converter.convert(token(Role.ADMIN));

        AccountPrincipal principal = (AccountPrincipal) authentication.getPrincipal();
        assertThat(principal.getAttributes()).isEmpty();
        assertThat(principal.<Object>getAttribute("role")).isNull();
    }

    // ---- Accounts that may no longer be used ----

    @Test
    void aDisabledAccountsTokenIsAnInvalidToken() {
        storedAccount(Role.ADMIN, false);

        assertThatThrownBy(() -> converter.convert(token(Role.ADMIN)))
                .isInstanceOf(InvalidBearerTokenException.class)
                .satisfies(rejection -> assertThat(((OAuth2AuthenticationException) rejection).getError().getErrorCode())
                        .isEqualTo(BearerTokenErrorCodes.INVALID_TOKEN));
    }

    @Test
    void aDeletedAccountsTokenIsAnInvalidToken() {
        when(users.findAccountStatus(USER_ID)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> converter.convert(token(Role.STUDENT)))
                .isInstanceOf(InvalidBearerTokenException.class)
                .satisfies(rejection -> assertThat(((OAuth2AuthenticationException) rejection).getError().getErrorCode())
                        .isEqualTo(BearerTokenErrorCodes.INVALID_TOKEN));
    }

    // ---- The lookup fails: no decision is possible ----

    @ParameterizedTest
    @MethodSource("lookupFailures")
    void aFailedLookupDeniesAccessAsAServerErrorNotAsAnInvalidToken(RuntimeException failure) {
        when(users.findAccountStatus(USER_ID)).thenThrow(failure);

        assertThatThrownBy(() -> converter.convert(token(Role.ADMIN)))
                .isExactlyInstanceOf(InternalAuthenticationServiceException.class)
                .hasCause(failure);
    }

    static Stream<RuntimeException> lookupFailures() {
        return Stream.of(
                new CannotCreateTransactionException("Could not open JPA EntityManager for transaction"),
                new DataAccessResourceFailureException("Connection refused"),
                new QueryTimeoutException("Query timed out"),
                new IllegalStateException("a bug in the lookup"));
    }

    // ---- CurrentUser comes only from a loaded account ----

    @Test
    void anAuthenticationBuiltFromTheTokenAloneHasNoCurrentUser() {
        // As Spring Security's defaults (or a test helper) would build it: authorities straight from
        // the token, no account loaded. It must not yield a CurrentUser with a claim-derived role.
        JwtAuthenticationToken tokenOnly = new JwtAuthenticationToken(
                token(Role.ADMIN), List.of(new SimpleGrantedAuthority("ROLE_ADMIN")));

        assertThat(CurrentUser.from(tokenOnly)).isEmpty();
        assertThat(CurrentUser.from(null)).isEmpty();
    }

    // ---- Helpers ----

    private void storedAccount(Role role, boolean enabled) {
        when(users.findAccountStatus(USER_ID)).thenReturn(Optional.of(new AccountStatus(USER_ID, role, enabled)));
    }

    /** A token as the decoder hands it over after validation; only its claims matter here. */
    private static Jwt token(Role roleClaim) {
        return Jwt.withTokenValue("header.payload.signature")
                .header("alg", "HS256")
                .header("typ", "JWT")
                .issuer("study-room-reservation")
                .subject(Long.toString(USER_ID))
                .issuedAt(ISSUED_AT)
                .expiresAt(ISSUED_AT.plusSeconds(3600))
                .jti("a6d0c7a4-0f4e-4d55-9a49-6a1f1c1d2e3f")
                .claim("role", roleClaim.name())
                .build();
    }

    private static List<String> authorities(AbstractAuthenticationToken authentication) {
        return authentication.getAuthorities().stream().map(GrantedAuthority::getAuthority).toList();
    }
}

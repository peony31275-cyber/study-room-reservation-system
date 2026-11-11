package com.studyroom.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.studyroom.support.MutableClock;
import com.studyroom.user.Role;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import org.junit.jupiter.api.Test;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;

/** Access tokens carry exactly the claims the server decides, with times from the injected clock. */
class TokenServiceTest {

    /** Not a whole second, to show that token times are truncated to seconds. */
    private static final Instant NOW = Instant.parse("2026-11-10T15:30:00.123456Z");

    private final MutableClock clock = new MutableClock(NOW);
    private final JwtProperties properties = properties(Duration.ofMinutes(60));
    private final TokenService tokens = new TokenService(new JwtConfig().jwtEncoder(properties), properties, clock);
    private final JwtDecoder decoder = new JwtConfig().jwtDecoder(properties, clock);

    @Test
    void aTokenCarriesTheServerDerivedClaims() {
        Jwt jwt = decoder.decode(tokens.issue(42, Role.STUDENT).value());

        assertThat(jwt.getHeaders()).containsEntry("alg", "HS256").containsEntry("typ", "JWT");
        assertThat(jwt.getClaims()).containsOnlyKeys("iss", "sub", "iat", "exp", "jti", "role");
        assertThat(jwt.getClaimAsString("iss")).isEqualTo("test-issuer");
        assertThat(jwt.getSubject()).isEqualTo("42");
        assertThat(jwt.getClaimAsString("role")).isEqualTo("STUDENT");
        assertThat(jwt.getId()).matches("[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}");
    }

    @Test
    void timesComeFromTheClockInWholeSeconds() {
        AccessToken token = tokens.issue(42, Role.STUDENT);
        Jwt jwt = decoder.decode(token.value());

        assertThat(jwt.getIssuedAt()).isEqualTo(Instant.parse("2026-11-10T15:30:00Z")).isEqualTo(token.issuedAt());
        assertThat(jwt.getExpiresAt()).isEqualTo(Instant.parse("2026-11-10T16:30:00Z")).isEqualTo(token.expiresAt());
        assertThat(token.expiresInSeconds()).isEqualTo(3600);
    }

    @Test
    void theLifetimeIsConfigurable() {
        JwtProperties shortLived = properties(Duration.ofMinutes(15));
        AccessToken token = new TokenService(new JwtConfig().jwtEncoder(shortLived), shortLived, clock)
                .issue(42, Role.STUDENT);

        assertThat(token.expiresInSeconds()).isEqualTo(900);
    }

    @Test
    void anAdminTokenCarriesTheAdminRole() {
        Jwt jwt = decoder.decode(tokens.issue(7, Role.ADMIN).value());

        assertThat(jwt.getSubject()).isEqualTo("7");
        assertThat(jwt.getClaimAsString("role")).isEqualTo("ADMIN");
    }

    @Test
    void everyTokenHasItsOwnId() {
        String first = decoder.decode(tokens.issue(42, Role.STUDENT).value()).getId();
        String second = decoder.decode(tokens.issue(42, Role.STUDENT).value()).getId();

        assertThat(first).isNotEqualTo(second);
    }

    @Test
    void toStringNeverShowsTheToken() {
        AccessToken token = tokens.issue(42, Role.STUDENT);

        assertThat(token.toString()).doesNotContain(token.value()).contains("value=<redacted>");
    }

    @Test
    void invalidArgumentsAreRejected() {
        assertThatThrownBy(() -> tokens.issue(0, Role.STUDENT)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> tokens.issue(42, null)).isInstanceOf(NullPointerException.class);
    }

    private static JwtProperties properties(Duration lifetime) {
        byte[] key = new byte[32];
        new SecureRandom().nextBytes(key);
        return new JwtProperties("test-issuer", Base64.getEncoder().encodeToString(key), lifetime);
    }
}

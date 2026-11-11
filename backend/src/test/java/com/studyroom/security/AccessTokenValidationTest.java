package com.studyroom.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.params.provider.Arguments.arguments;

import com.studyroom.support.MutableClock;
import com.studyroom.support.TestJwts;
import com.studyroom.user.Role;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.security.oauth2.jwt.BadJwtException;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;

/**
 * The access-token decoder against every kind of bad token.
 *
 * <p>Each rejection must be a {@link BadJwtException}, which Spring Security answers with 401
 * {@code invalid_token}. Any other exception would surface as a server error. Each case changes
 * exactly one thing from {@link #aHandBuiltTokenWithEveryRequiredClaimIsAccepted the accepted
 * baseline}.
 */
class AccessTokenValidationTest {

    private static final String ISSUER = "test-issuer";
    private static final Instant NOW = Instant.parse("2026-11-10T15:30:00Z");
    private static final byte[] KEY = randomBytes(32);

    private final MutableClock clock = new MutableClock(NOW);
    private final JwtProperties properties =
            new JwtProperties(ISSUER, Base64.getEncoder().encodeToString(KEY), Duration.ofMinutes(60));
    private final JwtDecoder decoder = new JwtConfig().jwtDecoder(properties, clock);
    private final TokenService tokens = new TokenService(new JwtConfig().jwtEncoder(properties), properties, clock);

    // ---- Accepted ----

    @Test
    void aTokenFromTheTokenServiceIsAccepted() {
        Jwt jwt = decoder.decode(tokens.issue(42, Role.STUDENT).value());

        assertThat(jwt.getSubject()).isEqualTo("42");
    }

    @Test
    void aHandBuiltTokenWithEveryRequiredClaimIsAccepted() {
        Jwt jwt = decoder.decode(TestJwts.hs256(validClaims(), KEY));

        assertThat(jwt.getClaimAsString("role")).isEqualTo("STUDENT");
    }

    @Test
    void aTokenIsAcceptedUntilItExpiresAndRejectedOneSecondLater() {
        String token = tokens.issue(42, Role.STUDENT).value();

        clock.advanceBy(Duration.ofMinutes(60));
        assertThat(decoder.decode(token).getSubject()).isEqualTo("42");

        clock.advanceBy(Duration.ofSeconds(1));
        assertRejected(token);
    }

    // ---- Rejected: signature, algorithm and structure ----

    @Test
    void aTokenSignedWithAnotherKeyIsRejected() {
        assertRejected(TestJwts.hs256(validClaims(), randomBytes(32)));
    }

    @Test
    void aTamperedPayloadIsRejected() {
        String token = tokens.issue(42, Role.STUDENT).value();
        Map<String, Object> claims = TestJwts.payload(token);
        claims.put("role", "ADMIN");

        assertRejected(TestJwts.withPayload(token, claims));
    }

    @Test
    void anUnsignedTokenIsRejected() {
        assertRejected(TestJwts.unsigned(validClaims()));
    }

    @Test
    void aTokenWithoutItsSignatureIsRejected() {
        String token = tokens.issue(42, Role.STUDENT).value();

        assertRejected(token.substring(0, token.lastIndexOf('.') + 1));
    }

    @ParameterizedTest
    @CsvSource({"HS384, HmacSHA384", "HS512, HmacSHA512"})
    void anotherHmacAlgorithmIsRejectedEvenWithTheRightKey(String algorithm, String jcaAlgorithm) {
        assertRejected(TestJwts.hmac(TestJwts.header(algorithm), validClaims(), KEY, jcaAlgorithm));
    }

    @Test
    void anHs256HeaderOnAnotherSignatureIsRejected() {
        assertRejected(TestJwts.hmac(TestJwts.header("HS256"), validClaims(), KEY, "HmacSHA512"));
    }

    @Test
    void anRsaSignedTokenIsRejected() {
        assertRejected(TestJwts.rs256(validClaims()));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "not-a-jwt",
            "a.b",
            "a.b.c",
            "...",
            "eyJhbGciOiJIUzI1NiJ9.e30",
            "eyJhbGciOiJIUzI1NiJ9.bm90IGpzb24.c2lnbmF0dXJl"})
    void aMalformedTokenIsRejected(String token) {
        assertRejected(token);
    }

    // ---- Rejected: header and claims ----

    @Test
    void aTokenOfAnotherTypeIsRejected() {
        Map<String, Object> header = TestJwts.header("HS256");
        header.put("typ", "at+jwt");

        assertRejected(TestJwts.hmac(header, validClaims(), KEY, "HmacSHA256"));
    }

    @Test
    void aTokenWithoutATypeIsRejected() {
        Map<String, Object> header = TestJwts.header("HS256");
        header.remove("typ");

        assertRejected(TestJwts.hmac(header, validClaims(), KEY, "HmacSHA256"));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("invalidClaims")
    void aTokenWithAnInvalidClaimIsRejected(String description, Consumer<Map<String, Object>> change) {
        Map<String, Object> claims = validClaims();
        change.accept(claims);

        assertRejected(TestJwts.hs256(claims, KEY));
    }

    static Stream<Arguments> invalidClaims() {
        return Stream.of(
                invalid("expired", claims -> claims.put("exp", NOW.minusSeconds(1).getEpochSecond())),
                invalid("issued in the future", claims -> claims.put("iat", NOW.plusSeconds(60).getEpochSecond())),
                invalid("another issuer", claims -> claims.put("iss", "someone-else")),
                invalid("no issuer", claims -> claims.remove("iss")),
                invalid("no subject", claims -> claims.remove("sub")),
                invalid("a subject that isn't a user id", claims -> claims.put("sub", "alice")),
                invalid("subject zero", claims -> claims.put("sub", "0")),
                invalid("a negative subject", claims -> claims.put("sub", "-1")),
                invalid("a subject beyond the long range", claims -> claims.put("sub", "99999999999999999999")),
                invalid("no expiry", claims -> claims.remove("exp")),
                invalid("an expiry that isn't a number", claims -> claims.put("exp", "tomorrow")),
                invalid("no issued-at", claims -> claims.remove("iat")),
                invalid("no token id", claims -> claims.remove("jti")),
                invalid("a blank token id", claims -> claims.put("jti", " ")),
                invalid("no role", claims -> claims.remove("role")),
                invalid("an unknown role", claims -> claims.put("role", "SUPERUSER")),
                invalid("a lower-case role", claims -> claims.put("role", "admin")),
                invalid("a role that is a number", claims -> claims.put("role", 1)),
                invalid("a role that is a list", claims -> claims.put("role", List.of("ADMIN"))));
    }

    private void assertRejected(String token) {
        assertThatThrownBy(() -> decoder.decode(token)).isInstanceOf(BadJwtException.class);
    }

    private static Map<String, Object> validClaims() {
        return TestJwts.validClaims(ISSUER, NOW);
    }

    private static Arguments invalid(String description, Consumer<Map<String, Object>> change) {
        return arguments(description, change);
    }

    private static byte[] randomBytes(int length) {
        byte[] bytes = new byte[length];
        new SecureRandom().nextBytes(bytes);
        return bytes;
    }
}

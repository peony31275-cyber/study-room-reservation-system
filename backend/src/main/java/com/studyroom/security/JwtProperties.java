package com.studyroom.security;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import java.time.Duration;
import java.util.Base64;
import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import org.hibernate.validator.constraints.time.DurationMax;
import org.hibernate.validator.constraints.time.DurationMin;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

/**
 * Access-token settings, bound from {@code studyroom.security.jwt.*} and checked at startup: the
 * application refuses to start when one is missing or invalid.
 *
 * <p>The secret never appears in output. {@link #toString()} leaves it out, and the startup checks
 * report what's wrong with it without quoting it.
 *
 * @param issuer              the {@code iss} claim of issued tokens, and the only issuer accepted
 * @param secret              the HS256 signing key: Base64 of at least 32 random bytes (256 bits).
 *                            It comes from external configuration (the {@code STUDYROOM_JWT_SECRET}
 *                            environment variable, or the git-ignored {@code .env} file in
 *                            development), never from source code
 * @param accessTokenLifetime how long an access token is valid: 1 minute to 24 hours
 */
@Validated
@ConfigurationProperties("studyroom.security.jwt")
public record JwtProperties(
        @NotBlank String issuer,
        @NotBlank(message = "must be set to a Base64-encoded random key of at least 32 bytes (see README)")
        String secret,
        @NotNull @DurationMin(minutes = 1) @DurationMax(hours = 24) Duration accessTokenLifetime) {

    /** HS256 needs a key at least as long as its 256-bit output (RFC 7518, section 3.2). */
    static final int MIN_KEY_BYTES = 32;

    private static final String INVALID_SECRET = "studyroom.security.jwt.secret must be a Base64-encoded key of at least "
            + MIN_KEY_BYTES + " bytes (256 bits). Generate one with 'openssl rand -base64 32' and set it as "
            + "STUDYROOM_JWT_SECRET (see README).";

    /**
     * The HS256 signing key, decoded from {@link #secret()}.
     *
     * @throws IllegalStateException if the secret isn't Base64 or is shorter than 256 bits. The
     *         message explains the requirement; it never contains the secret.
     */
    public SecretKey signingKey() {
        byte[] key;
        try {
            key = Base64.getDecoder().decode(secret.strip());
        } catch (IllegalArgumentException notBase64) {
            // Deliberately without the cause: the decoder's message can quote characters of the secret.
            throw new IllegalStateException(INVALID_SECRET);
        }
        if (key.length < MIN_KEY_BYTES) {
            throw new IllegalStateException(INVALID_SECRET);
        }
        return new SecretKeySpec(key, "HmacSHA256");
    }

    @Override
    public String toString() {
        return "JwtProperties[issuer=" + issuer + ", secret=<redacted>, accessTokenLifetime=" + accessTokenLifetime + "]";
    }
}

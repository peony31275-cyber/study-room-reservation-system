package com.studyroom.security;

import java.time.Duration;
import java.time.Instant;

/**
 * A signed access token and its validity window.
 *
 * @param value     the compact JWT. It's a credential, so {@link #toString()} leaves it out.
 * @param issuedAt  the {@code iat} claim
 * @param expiresAt the {@code exp} claim
 */
public record AccessToken(String value, Instant issuedAt, Instant expiresAt) {

    /** Seconds from issue to expiry, the {@code expires_in} of OAuth 2.0 token responses. */
    public long expiresInSeconds() {
        return Duration.between(issuedAt, expiresAt).toSeconds();
    }

    @Override
    public String toString() {
        return "AccessToken[value=<redacted>, issuedAt=" + issuedAt + ", expiresAt=" + expiresAt + "]";
    }
}

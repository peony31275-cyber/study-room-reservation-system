package com.studyroom.auth;

import com.studyroom.security.AccessToken;
import io.swagger.v3.oas.annotations.media.Schema;

/**
 * The body of a successful login, shaped like an OAuth 2.0 token response (RFC 6749, section 5.1).
 *
 * @param accessToken the JWT to send as {@code Authorization: Bearer <token>}. {@link #toString()}
 *                    leaves it out.
 * @param tokenType   always {@code Bearer}
 * @param expiresIn   seconds until the token expires
 */
record AccessTokenResponse(
        @Schema(description = "The JWT access token. Send it as `Authorization: Bearer <token>`.",
                example = "eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9.<claims>.<signature>")
        String accessToken,

        @Schema(description = "Always Bearer", example = BEARER) String tokenType,

        @Schema(description = "Seconds until the token expires", example = "3600") long expiresIn) {

    static final String BEARER = "Bearer";

    static AccessTokenResponse of(AccessToken token) {
        return new AccessTokenResponse(token.value(), BEARER, token.expiresInSeconds());
    }

    @Override
    public String toString() {
        return "AccessTokenResponse[accessToken=<redacted>, tokenType=" + tokenType + ", expiresIn=" + expiresIn + "]";
    }
}

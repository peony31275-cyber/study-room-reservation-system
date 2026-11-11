package com.studyroom.auth;

import com.studyroom.security.AccessToken;

/**
 * The body of a successful login, shaped like an OAuth 2.0 token response (RFC 6749, section 5.1).
 *
 * @param accessToken the JWT to send as {@code Authorization: Bearer <token>}. {@link #toString()}
 *                    leaves it out.
 * @param tokenType   always {@code Bearer}
 * @param expiresIn   seconds until the token expires
 */
record AccessTokenResponse(String accessToken, String tokenType, long expiresIn) {

    static final String BEARER = "Bearer";

    static AccessTokenResponse of(AccessToken token) {
        return new AccessTokenResponse(token.value(), BEARER, token.expiresInSeconds());
    }

    @Override
    public String toString() {
        return "AccessTokenResponse[accessToken=<redacted>, tokenType=" + tokenType + ", expiresIn=" + expiresIn + "]";
    }
}

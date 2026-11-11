package com.studyroom.security;

import com.studyroom.user.Role;
import java.util.Objects;
import java.util.Optional;
import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;

/**
 * The authenticated user making the current request, read from the validated access token.
 *
 * <p>A controller gets it by declaring a {@code CurrentUser} parameter (see
 * {@link CurrentUserArgumentResolver}). Services receive it as an argument and don't read the
 * security context themselves, so the identity a service acts for is always explicit.
 *
 * @param id   the account id ({@code sub})
 * @param role the role the server put into the token at login
 */
public record CurrentUser(long id, Role role) {

    public CurrentUser {
        Objects.requireNonNull(role, "role must not be null");
    }

    public boolean isAdmin() {
        return role == Role.ADMIN;
    }

    /**
     * The current user, if {@code authentication} comes from one of this service's access tokens.
     * The decoder has validated the claims, so they parse.
     */
    static Optional<CurrentUser> from(Authentication authentication) {
        if (authentication instanceof JwtAuthenticationToken tokenAuthentication && tokenAuthentication.isAuthenticated()) {
            Jwt token = tokenAuthentication.getToken();
            return Optional.of(new CurrentUser(
                    Long.parseLong(token.getSubject()),
                    Role.valueOf(token.getClaimAsString(AccessTokenClaims.ROLE))));
        }
        return Optional.empty();
    }
}

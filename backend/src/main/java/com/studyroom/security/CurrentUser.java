package com.studyroom.security;

import com.studyroom.user.Role;
import java.util.Objects;
import java.util.Optional;
import org.springframework.security.core.Authentication;

/**
 * The authenticated user making the current request: the access token's account, with the role
 * the database holds during this request.
 *
 * <p>A controller gets it by declaring a {@code CurrentUser} parameter (see
 * {@link CurrentUserArgumentResolver}). Services receive it as an argument and don't read the
 * security context themselves, so the identity a service acts for is always explicit. The parameter
 * comes from the access token, never from the request, so the API documentation leaves it out
 * ({@code OpenApiConfig}).
 *
 * @param id   the account id ({@code sub})
 * @param role the account's current role, read from the database for this request. Never the
 *             token's {@code role} claim, which may be out of date.
 */
public record CurrentUser(long id, Role role) {

    public CurrentUser {
        Objects.requireNonNull(role, "role must not be null");
    }

    public boolean isAdmin() {
        return role == Role.ADMIN;
    }

    /**
     * The current user, if {@code authentication} comes from one of this service's access tokens
     * and its account was loaded for this request ({@link AccountPrincipalConverter}).
     */
    static Optional<CurrentUser> from(Authentication authentication) {
        if (authentication != null && authentication.isAuthenticated()
                && authentication.getPrincipal() instanceof AccountPrincipal account) {
            return Optional.of(account.user());
        }
        return Optional.empty();
    }
}

package com.studyroom.security;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.core.OAuth2AuthenticatedPrincipal;

/**
 * The principal of a request authenticated with an access token: the token's account as the
 * database describes it during this request. {@link AccountPrincipalConverter} creates it after the
 * token has been validated.
 *
 * <p>Its one authority comes from the account's current role, never from the token's
 * {@code role} claim. {@link CurrentUser#from} reads the same {@link #user()}, so code and
 * authorization rules can't disagree about who the caller is.
 *
 * @param user the account id and its current role
 */
record AccountPrincipal(CurrentUser user) implements OAuth2AuthenticatedPrincipal {

    AccountPrincipal {
        Objects.requireNonNull(user, "user must not be null");
    }

    /** The account id, the same value as the token's {@code sub}. */
    @Override
    public String getName() {
        return Long.toString(user.id());
    }

    /** {@code ROLE_STUDENT} or {@code ROLE_ADMIN}, from the current role. */
    @Override
    public Collection<? extends GrantedAuthority> getAuthorities() {
        return List.of(new SimpleGrantedAuthority(AccessTokenClaims.ROLE_AUTHORITY_PREFIX + user.role().name()));
    }

    /**
     * None. The token's claims stay with the token, where they can't be mistaken for the account's
     * current state: its {@code role} claim may be out of date.
     */
    @Override
    public Map<String, Object> getAttributes() {
        return Map.of();
    }
}

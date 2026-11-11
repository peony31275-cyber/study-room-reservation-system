package com.studyroom.auth;

import com.studyroom.user.UserCredentials;
import java.util.Collection;
import java.util.List;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.userdetails.UserDetails;

/**
 * Presents an account's credentials to Spring Security's {@code DaoAuthenticationProvider}. The
 * record's {@code toString()} prints {@link UserCredentials#toString()}, which leaves out the hash.
 */
record LoginAccount(UserCredentials credentials) implements UserDetails {

    @Override
    public String getUsername() {
        return credentials.email();
    }

    @Override
    public String getPassword() {
        return credentials.passwordHash();
    }

    @Override
    public Collection<? extends GrantedAuthority> getAuthorities() {
        return List.of(new SimpleGrantedAuthority("ROLE_" + credentials.role().name()));
    }

    @Override
    public boolean isEnabled() {
        return credentials.enabled();
    }
}

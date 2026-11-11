package com.studyroom.user;

import java.util.Objects;

/**
 * What authorization needs to know about an account: its current role, and whether it may be used
 * at all. Read from the database on every authenticated request, never from the access token. It
 * carries no credentials and no personal data.
 *
 * @param userId  the account id
 * @param role    the account's role as stored now
 * @param enabled whether the account may be used
 */
public record AccountStatus(long userId, Role role, boolean enabled) {

    public AccountStatus {
        Objects.requireNonNull(role, "role must not be null");
    }
}

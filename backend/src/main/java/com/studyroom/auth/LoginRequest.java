package com.studyroom.auth;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * The body of {@code POST /api/v1/auth/login}. Any other member a client sends, such as a role, is
 * ignored: roles come from the database, never from the request.
 *
 * <p>The email's format isn't validated here. It's normalized (trimmed, lower-cased) and looked up,
 * and an address that matches no account gets the same answer as a wrong password. Format rules
 * belong to registration.
 *
 * @param email    the account's email, in any capitalization; normalized before the lookup
 * @param password the plain-text password. {@link #toString()} leaves it out.
 */
record LoginRequest(
        @NotBlank @Size(max = 254) String email,
        @NotBlank @Size(max = 128) String password) {

    @Override
    public String toString() {
        return "LoginRequest[email=<redacted>, password=<redacted>]";
    }
}

package com.studyroom.auth;

import com.studyroom.user.Role;
import com.studyroom.user.UserAccount;
import io.swagger.v3.oas.annotations.media.Schema;

/**
 * The body of a successful registration: the new account, built field by field, so the password
 * hash, the enabled flag and any future internal field can't reach a client by accident. It carries
 * no token; the client logs in separately.
 *
 * @param id       the account id
 * @param email    the stored, normalized email
 * @param fullName the stored display name
 * @param role     always {@code STUDENT}
 */
record RegistrationResponse(
        @Schema(description = "The new account's id", example = "7") long id,
        @Schema(description = "The email as stored: trimmed and lower-cased", example = "student@example.com") String email,
        @Schema(description = "The display name", example = "Test Student") String fullName,
        @Schema(description = "Always STUDENT for a registered account", example = "STUDENT") Role role) {

    static RegistrationResponse of(UserAccount account) {
        return new RegistrationResponse(account.id(), account.email(), account.fullName(), account.role());
    }
}

package com.studyroom.auth;

import com.studyroom.user.Role;
import com.studyroom.user.UserAccount;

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
record RegistrationResponse(long id, String email, String fullName, Role role) {

    static RegistrationResponse of(UserAccount account) {
        return new RegistrationResponse(account.id(), account.email(), account.fullName(), account.role());
    }
}

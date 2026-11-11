package com.studyroom.user;

/**
 * The API representation of an account. It's built field by field, so the password hash, the
 * enabled flag and future internal fields never reach a client by accident.
 */
record UserResponse(long id, String email, String fullName, Role role) {

    static UserResponse of(UserAccount account) {
        return new UserResponse(account.id(), account.email(), account.fullName(), account.role());
    }
}

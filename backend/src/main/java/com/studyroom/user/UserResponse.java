package com.studyroom.user;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * The API representation of an account. It's built field by field, so the password hash, the
 * enabled flag and future internal fields never reach a client by accident.
 */
record UserResponse(
        @Schema(description = "The account's id", example = "7") long id,
        @Schema(description = "The email as stored: trimmed and lower-cased", example = "student@example.com") String email,
        @Schema(description = "The display name", example = "Test Student") String fullName,
        @Schema(description = "STUDENT or ADMIN, as stored now", example = "STUDENT") Role role) {

    static UserResponse of(UserAccount account) {
        return new UserResponse(account.id(), account.email(), account.fullName(), account.role());
    }
}

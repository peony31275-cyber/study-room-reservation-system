package com.studyroom.user;

/**
 * An account as other modules see it. It never carries the password hash.
 *
 * @param id       the account id
 * @param email    the stored, normalized email
 * @param fullName the display name
 * @param role     the account's role
 */
public record UserAccount(long id, String email, String fullName, Role role) {

    static UserAccount of(User user) {
        return new UserAccount(user.getId(), user.getEmail(), user.getFullName(), user.getRole());
    }
}

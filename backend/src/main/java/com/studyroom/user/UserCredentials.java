package com.studyroom.user;

/**
 * An account's login credentials, for authentication only. Never return them from an API and never
 * log them: {@link #toString()} leaves out the password hash and the email.
 *
 * @param userId       the account id
 * @param email        the stored, normalized email
 * @param passwordHash the stored BCrypt hash
 * @param role         the account's role
 * @param enabled      whether the account may log in
 */
public record UserCredentials(long userId, String email, String passwordHash, Role role, boolean enabled) {

    static UserCredentials of(User user) {
        return new UserCredentials(user.getId(), user.getEmail(), user.passwordHash(), user.getRole(), user.isEnabled());
    }

    @Override
    public String toString() {
        return "UserCredentials[userId=" + userId + ", role=" + role + ", enabled=" + enabled + "]";
    }
}

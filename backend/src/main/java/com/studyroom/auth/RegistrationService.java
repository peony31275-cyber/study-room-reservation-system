package com.studyroom.auth;

import com.studyroom.user.UserAccount;
import com.studyroom.user.UserService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

/**
 * Registers student accounts.
 *
 * <p>The password is hashed with the application's {@link PasswordEncoder}, the same BCrypt
 * encoder the login verifies with, so a registered password works at login exactly as sent. The
 * plain text never leaves this method: the user module receives only the hash.
 *
 * <p>Deliberately not transactional. BCrypt is slow on purpose (tens of milliseconds), so the
 * password is hashed first, and only the insert runs in a transaction
 * ({@link UserService#registerStudent}). No database connection waits while a password is hashed.
 */
@Service
class RegistrationService {

    private static final Logger log = LoggerFactory.getLogger(RegistrationService.class);

    private final UserService users;
    private final PasswordEncoder passwordEncoder;

    RegistrationService(UserService users, PasswordEncoder passwordEncoder) {
        this.users = users;
        this.passwordEncoder = passwordEncoder;
    }

    /**
     * Creates an enabled student account. It doesn't log the user in: only the login endpoint
     * issues tokens.
     *
     * @param email    in any capitalization; stored normalized
     * @param password the plain text exactly as the client sent it. It must satisfy the
     *                 {@link PasswordPolicy}, which request validation has already checked.
     * @param fullName the display name; stored without surrounding whitespace
     * @throws DataIntegrityViolationException if an account already has this email, in any
     *         capitalization (constraint {@code app_user_email_unique}). The global exception handler
     *         answers it with 409 {@code DUPLICATE_EMAIL}.
     */
    UserAccount register(String email, String password, String fullName) {
        // Checked again because storing a password that breaks the rules would be a bug wherever the
        // call comes from. The message never includes the password.
        if (password == null || password.isBlank() || PasswordPolicy.problemWith(password).isPresent()) {
            throw new IllegalArgumentException("The password doesn't meet the password rules");
        }
        UserAccount account = users.registerStudent(email, passwordEncoder.encode(password), fullName);
        log.info("Registered student account {}", account.id());
        return account;
    }
}

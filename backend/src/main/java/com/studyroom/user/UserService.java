package com.studyroom.user;

import com.studyroom.common.error.ResourceNotFoundException;
import java.util.Optional;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * The user module's operations for other modules, which never use {@link UserRepository}
 * directly. Credentials are available only through {@link #findCredentials}, for authentication;
 * {@link #findAccountStatus} serves authorization, and {@link #registerStudent} creates accounts.
 */
@Service
public class UserService {

    private final UserRepository users;

    UserService(UserRepository users) {
        this.users = users;
    }

    /**
     * The credentials of the account with this email, for authentication only.
     *
     * @param email in any capitalization, with or without surrounding whitespace. It's normalized
     *              exactly like stored emails ({@link User#normalizeEmail}).
     */
    @Transactional(readOnly = true)
    public Optional<UserCredentials> findCredentials(String email) {
        return users.findByEmail(User.normalizeEmail(email)).map(UserCredentials::of);
    }

    /**
     * The account's current role and enabled flag, for authorization. Spring Security calls this
     * for every request that carries a valid access token, so the decision always follows the
     * database (see {@code AccountPrincipalConverter}). It's a single primary-key lookup that loads
     * neither the password hash nor personal data.
     *
     * @return empty if no account has this id, for example because it was deleted
     */
    @Transactional(readOnly = true)
    public Optional<AccountStatus> findAccountStatus(long userId) {
        return users.findStatusById(userId);
    }

    /**
     * The account with this id, without credentials.
     *
     * @throws ResourceNotFoundException if no such account exists
     */
    @Transactional(readOnly = true)
    public UserAccount getAccount(long id) {
        return users.findById(id).map(UserAccount::of).orElseThrow(() -> ResourceNotFoundException.of("User", id));
    }

    /**
     * Creates an enabled {@link Role#STUDENT} account. There's deliberately no role parameter: an
     * account created here can't be anything else.
     *
     * <p>The database decides whether the email is free, under concurrency too: its unique
     * constraint {@code app_user_email_unique} on the normalized address admits exactly one of any
     * number of competing inserts. A duplicate surfaces here as a
     * {@link org.springframework.dao.DataIntegrityViolationException}, which
     * {@code GlobalExceptionHandler} answers with 409 {@code DUPLICATE_EMAIL}. There's no
     * {@code existsByEmail} pre-check: it couldn't close that race, and the insert answers in the same
     * round trip.
     *
     * <p>The transaction covers only the insert, which is flushed here so a violation surfaces inside
     * it. A failed registration leaves nothing behind.
     *
     * @param email        in any capitalization; stored normalized ({@link User#normalizeEmail})
     * @param passwordHash the BCrypt hash, never the plain text
     * @param fullName     the display name; stored without surrounding whitespace
     */
    @Transactional
    public UserAccount registerStudent(String email, String passwordHash, String fullName) {
        User account = users.saveAndFlush(new User(email, passwordHash, fullName, Role.STUDENT));
        return UserAccount.of(account);
    }
}

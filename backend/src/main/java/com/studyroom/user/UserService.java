package com.studyroom.user;

import com.studyroom.common.error.ResourceNotFoundException;
import java.util.Optional;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * The user module's operations for other modules, which never use {@link UserRepository}
 * directly. Credentials are available only through {@link #findCredentials}, for authentication;
 * {@link #findAccountStatus} serves authorization.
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
}

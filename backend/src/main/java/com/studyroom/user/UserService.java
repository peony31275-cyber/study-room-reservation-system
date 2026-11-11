package com.studyroom.user;

import com.studyroom.common.error.ResourceNotFoundException;
import java.util.Optional;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * The user module's operations for other modules, which never use {@link UserRepository}
 * directly. Credentials are available only through {@link #findCredentials}, for authentication.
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
     * The account with this id, without credentials.
     *
     * @throws ResourceNotFoundException if no such account exists
     */
    @Transactional(readOnly = true)
    public UserAccount getAccount(long id) {
        return users.findById(id).map(UserAccount::of).orElseThrow(() -> ResourceNotFoundException.of("User", id));
    }
}

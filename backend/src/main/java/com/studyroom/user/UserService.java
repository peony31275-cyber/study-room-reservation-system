package com.studyroom.user;

import com.studyroom.common.error.ResourceNotFoundException;
import java.time.Duration;
import java.util.Collection;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * The user module's operations for other modules, which never use {@link UserRepository}
 * directly. Credentials are available only through {@link #findCredentials}, for authentication;
 * {@link #findAccountStatus} serves authorization, {@link #lockAccount} bookings, and
 * {@link #registerStudent} creates accounts.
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
     * The account's current role and enabled flag, read under a row lock that the caller's
     * transaction holds until it ends. A booking starts with it: it serializes the bookings of one
     * account, so each one counts that account's reservations only after the previous one has
     * committed, and it gives the final word on whether the account may still book, whatever the
     * per-request lookup read moments earlier.
     *
     * <p>The lock is {@code FOR NO KEY UPDATE}. It conflicts with itself and with any update of the
     * row, such as disabling the account, which therefore waits for the booking, or is waited for. It
     * doesn't conflict with plain reads, the per-request lookup included, or with the
     * {@code FOR KEY SHARE} locks that foreign-key checks take, so other accounts' bookings and
     * reservations that refer to this account never wait for it.
     *
     * @return empty if no account has this id
     * @throws org.springframework.transaction.IllegalTransactionStateException outside a transaction,
     *         where the lock would be released at once
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public Optional<AccountStatus> lockAccount(long userId) {
        return users.lockStatusById(userId).map(UserService::status);
    }

    /**
     * {@link #lockAccount(long)}, bounding every lock wait of the caller's transaction from here on,
     * this lock's own included: the same statement sets PostgreSQL's {@code lock_timeout} for the rest
     * of the transaction before it waits for the row. Any later wait for a lock that lasts longer than
     * {@code lockTimeout} fails with SQLSTATE {@code 55P03}, and the bound ends with the transaction.
     *
     * @param lockTimeout positive, in whole milliseconds
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public Optional<AccountStatus> lockAccount(long userId, Duration lockTimeout) {
        if (lockTimeout.isNegative() || lockTimeout.isZero() || lockTimeout.toNanosPart() % 1_000_000 != 0) {
            throw new IllegalArgumentException("lockTimeout must be positive whole milliseconds, not " + lockTimeout);
        }
        return users.lockStatusByIdBoundingLockWaits(userId, lockTimeout.toMillis() + "ms").map(UserService::status);
    }

    private static AccountStatus status(UserRepository.LockedAccount row) {
        return new AccountStatus(row.getId(), Role.valueOf(row.getRole()), row.getEnabled());
    }

    /**
     * The id, name and email of each of these accounts, by id, in a single query however many
     * there are; none for an id that has no account. For listings that show who an account is.
     */
    @Transactional(readOnly = true)
    public Map<Long, UserSummary> findSummaries(Collection<Long> userIds) {
        if (userIds.isEmpty()) {
            return Map.of();
        }
        return users.findSummariesByIdIn(Set.copyOf(userIds)).stream()
                .collect(Collectors.toMap(UserSummary::id, Function.identity()));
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

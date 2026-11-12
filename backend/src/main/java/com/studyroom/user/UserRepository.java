package com.studyroom.user;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

/**
 * Spring Data JPA repository for {@link User}. Saving and lookup by id come from
 * {@link JpaRepository}.
 *
 * <p>Package-private on purpose. Other modules go through {@link UserService}, never through this
 * repository directly.
 */
interface UserRepository extends JpaRepository<User, Long> {

    /**
     * Finds the account with the given email.
     *
     * @param normalizedEmail an address in the form produced by {@link User#normalizeEmail(String)}
     */
    Optional<User> findByEmail(String normalizedEmail);

    /**
     * Tells whether an account with the given email exists.
     *
     * @param normalizedEmail an address in the form produced by {@link User#normalizeEmail(String)}
     */
    boolean existsByEmail(String normalizedEmail);

    /**
     * Reads the account's id, role and enabled flag, and nothing else. The entity isn't loaded, so
     * neither the password hash nor the email leaves the database. Authorization runs this
     * primary-key lookup on every authenticated request.
     */
    @Query("select new com.studyroom.user.AccountStatus(u.id, u.role, u.enabled) from User u where u.id = ?1")
    Optional<AccountStatus> findStatusById(long id);

    /**
     * Reads the account's id, role and enabled flag like {@link #findStatusById}, and locks its row
     * {@code FOR NO KEY UPDATE} until the calling transaction ends. Native SQL, so the lock mode is
     * exactly the one written here, whatever Hibernate's dialect would choose. If another transaction
     * is changing the row, this waits for it and then reads the row as that transaction committed it.
     */
    @Query(value = "SELECT id, role, enabled FROM app_user WHERE id = :id FOR NO KEY UPDATE", nativeQuery = true)
    Optional<LockedAccount> lockStatusById(long id);

    /** The id, name and email of each of these accounts, in a single query; nothing else is read. */
    @Query("select new com.studyroom.user.UserSummary(u.id, u.fullName, u.email) from User u where u.id in :ids")
    List<UserSummary> findSummariesByIdIn(Collection<Long> ids);

    /** The columns {@link #lockStatusById} reads, as a projection. */
    interface LockedAccount {

        Long getId();

        String getRole();

        Boolean getEnabled();
    }
}

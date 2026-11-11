package com.studyroom.user;

import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;

/**
 * Spring Data JPA repository for {@link User}. Saving and lookup by id come from
 * {@link JpaRepository}.
 *
 * <p>Package-private on purpose. Other modules must go through the user module's services (added
 * with registration and login), never through this repository directly.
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
}

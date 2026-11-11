package com.studyroom.user;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.studyroom.common.error.ResourceNotFoundException;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

/** The user module's service: the only way other modules reach accounts and credentials. */
class UserServiceTest {

    private static final String HASH = "$2a$10$abcdefghijklmnopqrstuv0123456789ABCDEFGHIJKLMNOPQRSTU";

    private final UserRepository repository = mock(UserRepository.class);
    private final UserService users = new UserService(repository);

    @Test
    void credentialsAreLookedUpByTheNormalizedEmail() {
        users.findCredentials("  Student@Example.COM ");

        verify(repository).findByEmail("student@example.com");
    }

    @Test
    void credentialsCarryTheStoredHashRoleAndStatus() {
        User user = storedUser(7L, "student@example.com", Role.STUDENT);
        user.disable();
        when(repository.findByEmail("student@example.com")).thenReturn(Optional.of(user));

        assertThat(users.findCredentials("student@example.com"))
                .contains(new UserCredentials(7L, "student@example.com", HASH, Role.STUDENT, false));
    }

    @Test
    void credentialsNeverPrintTheHashOrTheEmail() {
        UserCredentials credentials = new UserCredentials(7L, "student@example.com", HASH, Role.STUDENT, true);

        assertThat(credentials.toString()).doesNotContain(HASH, "student@example.com").contains("userId=7");
    }

    @Test
    void anUnknownEmailHasNoCredentials() {
        when(repository.findByEmail("nobody@example.com")).thenReturn(Optional.empty());

        assertThat(users.findCredentials("nobody@example.com")).isEmpty();
    }

    @Test
    void anAccountIsReturnedWithoutCredentials() {
        when(repository.findById(7L)).thenReturn(Optional.of(storedUser(7L, "admin@example.com", Role.ADMIN)));

        assertThat(users.getAccount(7L)).isEqualTo(new UserAccount(7L, "admin@example.com", "Ada Admin", Role.ADMIN));
        assertThat(UserAccount.class.getRecordComponents())
                .extracting(component -> component.getName())
                .containsExactly("id", "email", "fullName", "role");
    }

    @Test
    void aMissingAccountIsNotFound() {
        when(repository.findById(99L)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> users.getAccount(99L))
                .isInstanceOf(ResourceNotFoundException.class)
                .hasMessage("User 99 was not found.");
    }

    @Test
    void theAccountStatusComesFromTheStatusProjection() {
        when(repository.findStatusById(7L)).thenReturn(Optional.of(new AccountStatus(7L, Role.ADMIN, false)));

        assertThat(users.findAccountStatus(7L)).contains(new AccountStatus(7L, Role.ADMIN, false));
    }

    @Test
    void aMissingAccountHasNoStatus() {
        when(repository.findStatusById(99L)).thenReturn(Optional.empty());

        assertThat(users.findAccountStatus(99L)).isEmpty();
    }

    @Test
    void theAccountStatusCarriesNeitherCredentialsNorPersonalData() {
        assertThat(AccountStatus.class.getRecordComponents())
                .extracting(component -> component.getName())
                .containsExactly("userId", "role", "enabled");
    }

    private static User storedUser(long id, String email, Role role) {
        User user = new User(email, HASH, role == Role.ADMIN ? "Ada Admin" : "Sam Student", role);
        ReflectionTestUtils.setField(user, "id", id);
        return user;
    }
}

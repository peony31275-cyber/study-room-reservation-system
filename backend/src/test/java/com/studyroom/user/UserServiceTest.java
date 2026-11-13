package com.studyroom.user;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.studyroom.common.error.ResourceNotFoundException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.dao.DataIntegrityViolationException;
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

    // ---- Registration ----

    @Test
    void registeringCreatesAnEnabledStudentWithTheGivenHash() {
        when(repository.saveAndFlush(any(User.class))).thenAnswer(invocation -> {
            User user = invocation.getArgument(0);
            ReflectionTestUtils.setField(user, "id", 8L);
            return user;
        });

        UserAccount account = users.registerStudent("  New.Student@Example.COM ", HASH, "  New Student ");

        ArgumentCaptor<User> saved = ArgumentCaptor.forClass(User.class);
        verify(repository).saveAndFlush(saved.capture());
        User user = saved.getValue();
        assertThat(user.getEmail()).isEqualTo("new.student@example.com");
        assertThat(user.passwordHash()).isEqualTo(HASH);
        assertThat(user.getFullName()).isEqualTo("New Student");
        assertThat(user.getRole()).isEqualTo(Role.STUDENT);
        assertThat(user.isEnabled()).isTrue();
        assertThat(account).isEqualTo(new UserAccount(8L, "new.student@example.com", "New Student", Role.STUDENT));
    }

    @Test
    void aDuplicateEmailSurfacesFromTheInsertWithoutAPreCheck() {
        DataIntegrityViolationException duplicate = new DataIntegrityViolationException("duplicate key");
        when(repository.saveAndFlush(any(User.class))).thenThrow(duplicate);

        assertThatThrownBy(() -> users.registerStudent("student@example.com", HASH, "Sam Student")).isSameAs(duplicate);

        verify(repository, never()).existsByEmail(anyString());
    }

    @Test
    void theAccountStatusCarriesNeitherCredentialsNorPersonalData() {
        assertThat(AccountStatus.class.getRecordComponents())
                .extracting(component -> component.getName())
                .containsExactly("userId", "role", "enabled");
    }

    @Test
    void aLockedAccountIsReadAsItsCurrentRoleAndStatus() {
        when(repository.lockStatusById(7L)).thenReturn(Optional.of(lockedRow(7L, "ADMIN", false)));

        assertThat(users.lockAccount(7L)).contains(new AccountStatus(7L, Role.ADMIN, false));
    }

    @Test
    void anAccountThatIsGoneLocksNothing() {
        when(repository.lockStatusById(7L)).thenReturn(Optional.empty());

        assertThat(users.lockAccount(7L)).isEmpty();
    }

    @Test
    void aLockThatBoundsTheTransactionsLockWaitsHandsPostgreSqlTheBoundInMilliseconds() {
        when(repository.lockStatusByIdBoundingLockWaits(7L, "2000ms")).thenReturn(Optional.of(lockedRow(7L, "STUDENT", true)));

        assertThat(users.lockAccount(7L, Duration.ofSeconds(2))).contains(new AccountStatus(7L, Role.STUDENT, true));
        verify(repository, never()).lockStatusById(7L);
    }

    @Test
    void aBoundOnLockWaitsIsPositiveWholeMilliseconds() {
        for (Duration bound : List.of(Duration.ZERO, Duration.ofSeconds(-1), Duration.ofNanos(1_500_000))) {
            assertThatThrownBy(() -> users.lockAccount(7L, bound)).as("%s", bound).isInstanceOf(IllegalArgumentException.class);
        }
        verify(repository, never()).lockStatusByIdBoundingLockWaits(any(Long.class), anyString());
    }

    @Test
    void summariesComeKeyedByIdFromOneQuery() {
        when(repository.findSummariesByIdIn(Set.of(7L, 8L))).thenReturn(List.of(
                new UserSummary(7L, "Sam Student", "sam@example.com"), new UserSummary(8L, "Ada Admin", "ada@example.com")));

        assertThat(users.findSummaries(List.of(7L, 8L, 7L))).isEqualTo(Map.of(
                7L, new UserSummary(7L, "Sam Student", "sam@example.com"), 8L, new UserSummary(8L, "Ada Admin", "ada@example.com")));
    }

    @Test
    void noAccountsNeedNoQuery() {
        assertThat(users.findSummaries(List.of())).isEmpty();

        verify(repository, never()).findSummariesByIdIn(any());
    }

    @Test
    void aSummaryCarriesNoCredentialsOrStatus() {
        assertThat(UserSummary.class.getRecordComponents())
                .extracting(component -> component.getName())
                .containsExactly("id", "fullName", "email");
    }

    private static UserRepository.LockedAccount lockedRow(long id, String role, boolean enabled) {
        return new UserRepository.LockedAccount() {
            @Override
            public Long getId() {
                return id;
            }

            @Override
            public String getRole() {
                return role;
            }

            @Override
            public Boolean getEnabled() {
                return enabled;
            }
        };
    }

    private static User storedUser(long id, String email, Role role) {
        User user = new User(email, HASH, role == Role.ADMIN ? "Ada Admin" : "Sam Student", role);
        ReflectionTestUtils.setField(user, "id", id);
        return user;
    }
}

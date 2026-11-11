package com.studyroom.user;

import com.studyroom.common.persistence.AuditableEntity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.util.Locale;
import java.util.Objects;

/**
 * A student or administrator account, mapped to the {@code app_user} table.
 *
 * <p>The password hash never leaves the user module: there's no public getter for it, it's left
 * out of {@link #toString()}, and API responses are built from DTOs, never from this entity.
 */
@Entity
@Table(name = "app_user")
public class User extends AuditableEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "email", nullable = false, length = 254)
    private String email;

    @Column(name = "password_hash", nullable = false, length = 255)
    private String passwordHash;

    @Column(name = "full_name", nullable = false, length = 100)
    private String fullName;

    @Enumerated(EnumType.STRING)
    @Column(name = "role", nullable = false, length = 16)
    private Role role;

    @Column(name = "enabled", nullable = false)
    private boolean enabled;

    /** For JPA only. */
    protected User() {
    }

    /**
     * Creates an enabled account.
     *
     * @param email        in any capitalization; stored in normalized form (see {@link #normalizeEmail})
     * @param passwordHash an already-hashed password, never the plain text
     * @param fullName     the display name; surrounding whitespace is removed
     * @param role         the account's role
     */
    public User(String email, String passwordHash, String fullName, Role role) {
        this.email = normalizeEmail(email);
        this.passwordHash = requireText(passwordHash, "passwordHash");
        this.fullName = requireText(fullName, "fullName").strip();
        this.role = Objects.requireNonNull(role, "role must not be null");
        this.enabled = true;
    }

    /**
     * Returns the canonical stored form of an email address: surrounding whitespace removed and
     * lower-cased. Repository lookups by email expect this form.
     */
    public static String normalizeEmail(String email) {
        return requireText(email, "email").strip().toLowerCase(Locale.ROOT);
    }

    public Long getId() {
        return id;
    }

    public String getEmail() {
        return email;
    }

    public String getFullName() {
        return fullName;
    }

    public Role getRole() {
        return role;
    }

    public boolean isEnabled() {
        return enabled;
    }

    /** The stored password hash. Visible only inside the user module. */
    String passwordHash() {
        return passwordHash;
    }

    public void changeFullName(String newFullName) {
        this.fullName = requireText(newFullName, "fullName").strip();
    }

    public void disable() {
        this.enabled = false;
    }

    public void enable() {
        this.enabled = true;
    }

    /** Deliberately excludes the password hash and personal data such as the email. */
    @Override
    public String toString() {
        return "User[id=" + id + ", role=" + role + ", enabled=" + enabled + "]";
    }

    private static String requireText(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(name + " must not be blank");
        }
        return value;
    }
}

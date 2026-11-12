package com.studyroom.auth;

import com.studyroom.user.User;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Null;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/**
 * The body of {@code POST /api/v1/auth/register}.
 *
 * <p>Two fields are normalized here, before validation, so the rules check exactly what will be
 * stored:
 *
 * <ul>
 *   <li><strong>The email</strong> exactly as stored emails are ({@link User#normalizeEmail}):
 *       surrounding whitespace removed, lower-cased with {@code Locale.ROOT}. Its length limit and
 *       format apply to that form.</li>
 *   <li><strong>The full name</strong> without surrounding whitespace.</li>
 *   <li><strong>The password is never changed:</strong> not trimmed, not normalized
 *       ({@link PasswordPolicy}).</li>
 * </ul>
 *
 * <p>{@code role} and {@code enabled} exist only to be rejected, whatever their value: the server
 * decides both, and every registered account is an enabled student. A request that tries to set
 * either fails validation instead of being quietly accepted. Any other member a client sends is
 * rejected with 400 {@code MALFORMED_REQUEST}, as in every request body of this API. Only the three
 * fields above ever reach the new account.
 *
 * @param email    the login email
 * @param password the plain-text password. {@link #toString()} leaves it out.
 * @param fullName the display name
 * @param role     never accepted
 * @param enabled  never accepted
 */
record RegistrationRequest(
        @Schema(description = "The login email. Trimmed and lower-cased before it's checked and stored; then at most "
                + "254 characters, ASCII, with a dot in the domain.", example = "student@example.com")
        @NotBlank(message = RegistrationRequest.REQUIRED)
        @Size(max = 254, message = "must be at most 254 characters")
        @Email(regexp = RegistrationRequest.EMAIL_SHAPE, message = "must be a well-formed email address")
        String email,

        @Schema(description = "8 to 72 bytes in UTF-8 (BCrypt's limit), exactly as typed: never trimmed. Well-formed "
                + "Unicode without control characters.", format = "password", maxLength = PasswordPolicy.MAX_BYTES,
                example = "ExamplePassword123")
        @NotBlank(message = RegistrationRequest.REQUIRED) @ValidPassword String password,

        @Schema(description = "The display name: trimmed, then at most 100 characters on one line, in any script",
                example = "Test Student")
        @NotBlank(message = RegistrationRequest.REQUIRED)
        @Size(max = 100, message = "must be at most 100 characters")
        @Pattern(regexp = RegistrationRequest.NO_CONTROL_CHARACTERS,
                message = "must not contain control characters, such as line breaks or tabs")
        String fullName,

        @Schema(hidden = true)
        @Null(message = "can't be chosen: every registered account is a student")
        Object role,

        @Schema(hidden = true)
        @Null(message = "can't be chosen: new accounts are always enabled")
        Object enabled) {

    /**
     * What {@code @Email} doesn't require: ASCII only, no whitespace, exactly one {@code @}, and a
     * domain with at least one dot. {@code @Email} checks the finer syntax. ASCII keeps the
     * normalized form and the uniqueness check exact in both Java and PostgreSQL, and rules out
     * look-alike letters from other scripts.
     *
     * <p>The empty string matches too: Hibernate Validator applies this pattern even to empty
     * values, which {@code @NotBlank} already reports.
     */
    static final String EMAIL_SHAPE = "([\\x21-\\x7E&&[^@]]+@[a-z0-9-]+(\\.[a-z0-9-]+)+)?";

    /** No Unicode control characters (category Cc), such as NUL, tabs or line breaks. */
    static final String NO_CONTROL_CHARACTERS = "\\P{Cc}*";

    /**
     * Every message is spelled out rather than taken from Hibernate Validator's bundles, so it's the
     * same English text whatever the JVM's locale.
     */
    static final String REQUIRED = "must not be blank";

    RegistrationRequest {
        if (email != null) {
            email = email.isBlank() ? "" : User.normalizeEmail(email);
        }
        if (fullName != null) {
            fullName = fullName.strip();
        }
    }

    /** Leaves out the password, and the email and name, which are personal data. */
    @Override
    public String toString() {
        return "RegistrationRequest[email=<redacted>, password=<redacted>, fullName=<redacted>]";
    }
}

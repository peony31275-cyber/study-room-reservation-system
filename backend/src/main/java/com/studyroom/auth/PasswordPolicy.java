package com.studyroom.auth;

import java.nio.charset.StandardCharsets;
import java.util.Optional;

/**
 * The rules for plain-text passwords, shared by registration and login so both treat a password the
 * same way: as the exact UTF-8 bytes BCrypt hashes.
 *
 * <ul>
 *   <li><strong>Lengths are counted in UTF-8 bytes, not characters.</strong> BCrypt hashes bytes and
 *       reads at most {@value #MAX_BYTES} of them; Spring Security refuses to hash more. An ASCII
 *       character takes one byte, others two to four, so 25 Chinese characters (75 bytes) are too
 *       long while 4 of them (12 bytes) are long enough.</li>
 *   <li><strong>The password must be well-formed Unicode.</strong> A string with an unpaired
 *       surrogate, which a JSON escape for half of a surrogate pair produces, can't be encoded as
 *       UTF-8 without loss: Java would substitute {@code ?}, and BCrypt would hash something other
 *       than what was sent.</li>
 *   <li><strong>No control characters</strong> (Unicode category Cc), such as NUL, tab or line
 *       breaks. They can't be typed into a password field, so one usually means a copy-paste
 *       mistake, and NUL ends the input of BCrypt implementations written in C.</li>
 *   <li><strong>Nothing else is checked, and nothing is changed.</strong> A password is never
 *       trimmed or Unicode-normalized. It's hashed exactly as sent, so the user must type it exactly
 *       that way again.</li>
 * </ul>
 *
 * <p>Registration enforces all of them ({@link ValidPassword}), and so does the demo-data seeder for
 * the demo password. Login applies only the rules that decide which bytes BCrypt would compare:
 * well-formedness and the upper limit.
 */
public final class PasswordPolicy {

    static final int MIN_BYTES = 8;
    static final int MAX_BYTES = 72;

    static final String TOO_SHORT = "must be at least " + MIN_BYTES + " bytes long in UTF-8";
    static final String TOO_LONG = "must be at most " + MAX_BYTES + " bytes long in UTF-8";
    static final String MALFORMED = "must be valid Unicode text";
    static final String CONTROL_CHARACTERS = "must not contain control characters, such as line breaks or tabs";

    private PasswordPolicy() {
    }

    /**
     * Why the password breaks the rules, as a message for the client, or empty if it doesn't. The
     * message never quotes the password.
     */
    public static Optional<String> problemWith(String password) {
        if (!isWellFormed(password)) {
            return Optional.of(MALFORMED);
        }
        if (password.codePoints().anyMatch(codePoint -> Character.getType(codePoint) == Character.CONTROL)) {
            return Optional.of(CONTROL_CHARACTERS);
        }
        int bytes = utf8Length(password);
        if (bytes < MIN_BYTES) {
            return Optional.of(TOO_SHORT);
        }
        if (bytes > MAX_BYTES) {
            return Optional.of(TOO_LONG);
        }
        return Optional.empty();
    }

    /** Whether every surrogate in the text is part of a pair, so it encodes as UTF-8 without loss. */
    static boolean isWellFormed(String text) {
        for (int i = 0; i < text.length(); i++) {
            char current = text.charAt(i);
            if (Character.isHighSurrogate(current)) {
                if (i + 1 == text.length() || !Character.isLowSurrogate(text.charAt(i + 1))) {
                    return false;
                }
                i++;
            } else if (Character.isLowSurrogate(current)) {
                return false;
            }
        }
        return true;
    }

    /** The number of bytes BCrypt would hash. Exact for well-formed text. */
    static int utf8Length(String text) {
        return text.getBytes(StandardCharsets.UTF_8).length;
    }
}

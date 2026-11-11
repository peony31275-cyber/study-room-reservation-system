package com.studyroom.security;

import com.studyroom.user.Role;
import java.util.Arrays;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * The claim contract of this service's access tokens: the private claim it adds to the registered
 * ones ({@code iss}, {@code sub}, {@code iat}, {@code exp}, {@code jti}), and the checks applied when
 * a token comes back.
 *
 * <p>Every check takes {@code Object}: a claim of an unexpected JSON type (a number instead of a
 * string, say) must make the token invalid, never cause an exception.
 */
final class AccessTokenClaims {

    /** The account's role, one of {@link Role}'s names. Only the server sets it, at login. */
    static final String ROLE = "role";

    /** Spring Security's prefix for role authorities: {@code STUDENT} becomes {@code ROLE_STUDENT}. */
    static final String ROLE_AUTHORITY_PREFIX = "ROLE_";

    private static final Pattern USER_ID = Pattern.compile("[1-9][0-9]{0,18}");
    private static final Set<String> ROLE_NAMES =
            Arrays.stream(Role.values()).map(Enum::name).collect(Collectors.toUnmodifiableSet());

    private AccessTokenClaims() {
    }

    /** A {@code sub} that names a user: a positive {@code long} in plain decimal form. */
    static boolean isUserId(Object subject) {
        if (!(subject instanceof String text) || !USER_ID.matcher(text).matches()) {
            return false;
        }
        try {
            Long.parseLong(text);
            return true;
        } catch (NumberFormatException beyondLongRange) {
            return false;
        }
    }

    /** A {@code role} that is exactly one of the {@link Role} names. */
    static boolean isRole(Object role) {
        return role instanceof String name && ROLE_NAMES.contains(name);
    }

    /** A non-blank string claim, such as {@code jti}. */
    static boolean isPresent(Object value) {
        return value instanceof String text && !text.isBlank();
    }
}

package com.studyroom.security;

import com.studyroom.user.AccountStatus;
import com.studyroom.user.UserService;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.convert.converter.Converter;
import org.springframework.security.authentication.InternalAuthenticationServiceException;
import org.springframework.security.oauth2.core.OAuth2AuthenticatedPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.InvalidBearerTokenException;

/**
 * Loads the account behind a validated access token, on every request, so authorization follows
 * the database and never the token. Spring Security's {@code JwtAuthenticationConverter} calls it
 * once the decoder has verified the signature and the claims; tokens that fail those checks never
 * cause a lookup.
 *
 * <ul>
 *   <li><strong>The account exists and is enabled:</strong> an {@link AccountPrincipal} with the
 *       account's current role. A role changed since login applies at once, in both directions.</li>
 *   <li><strong>The account was deleted or disabled:</strong> {@link InvalidBearerTokenException},
 *       which answers 401 {@code INVALID_ACCESS_TOKEN}. Both cases get the same answer.</li>
 *   <li><strong>The lookup itself fails</strong>, because the database is down for example:
 *       {@link InternalAuthenticationServiceException}. Access is denied (fail closed), and
 *       {@link ProblemAuthenticationFailureHandler} answers with a 500, or with a 503 if the lookup
 *       only found no free connection in the pool.</li>
 * </ul>
 */
final class AccountPrincipalConverter implements Converter<Jwt, OAuth2AuthenticatedPrincipal> {

    private static final Logger log = LoggerFactory.getLogger(AccountPrincipalConverter.class);

    private final UserService users;

    AccountPrincipalConverter(UserService users) {
        this.users = users;
    }

    @Override
    public OAuth2AuthenticatedPrincipal convert(Jwt token) {
        // The decoder accepts only tokens whose sub is a positive long (JwtConfig), so this parses.
        long userId = Long.parseLong(token.getSubject());

        AccountStatus account = currentStatus(userId).orElseThrow(() -> rejected(userId, "no longer exists"));
        if (!account.enabled()) {
            throw rejected(userId, "is disabled");
        }
        return new AccountPrincipal(new CurrentUser(userId, account.role()));
    }

    private Optional<AccountStatus> currentStatus(long userId) {
        try {
            return users.findAccountStatus(userId);
        } catch (RuntimeException lookupFailure) {
            // Without the account's current state there's nothing to decide on, so access is denied.
            // It mustn't become a 401 either: the token may well be valid, and a 401 would tell the
            // client to discard it.
            throw new InternalAuthenticationServiceException("Couldn't load the account of an access token", lookupFailure);
        }
    }

    private static InvalidBearerTokenException rejected(long userId, String reason) {
        // Kept at info level: a token outliving its account's access is worth an audit trail.
        log.info("Access token rejected: account {} {}", userId, reason);
        return new InvalidBearerTokenException("The token's account " + reason);
    }
}

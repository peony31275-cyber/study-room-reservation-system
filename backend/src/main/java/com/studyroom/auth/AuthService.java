package com.studyroom.auth;

import com.studyroom.security.AccessToken;
import com.studyroom.security.TokenService;
import com.studyroom.user.UserCredentials;
import com.studyroom.user.UserService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.InternalAuthenticationServiceException;
import org.springframework.security.authentication.ProviderManager;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.authentication.dao.DaoAuthenticationProvider;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

/**
 * Logs users in: verifies the email and password, then issues an access token.
 *
 * <p>Credentials are checked by Spring Security's {@link DaoAuthenticationProvider}. Its defaults
 * keep failures indistinguishable, in the answer and in timing:
 *
 * <ul>
 *   <li>For an unknown email, it still runs one BCrypt comparison, against a dummy hash.</li>
 *   <li>For a disabled account, it still checks the password before rejecting the account.</li>
 *   <li>A missing account is reported as bad credentials.</li>
 * </ul>
 *
 * <p>Every rejection then becomes the same {@link InvalidCredentialsException}. Passwords and tokens
 * are never logged.
 *
 * <p>The authentication manager is private to this service. It isn't a bean, so it can't become
 * the parent of the token-checking authentication in the security filter chain.
 */
@Service
class AuthService {

    /**
     * BCrypt reads only the first 72 bytes of a password, and Spring Security refuses to hash a
     * longer one. A longer password therefore can't be anyone's; it's rejected without a lookup.
     * The same limit applies at registration ({@link PasswordPolicy}).
     */
    static final int MAX_PASSWORD_BYTES = PasswordPolicy.MAX_BYTES;

    private static final Logger log = LoggerFactory.getLogger(AuthService.class);

    private final AuthenticationManager authenticationManager;
    private final TokenService tokens;

    AuthService(UserService users, PasswordEncoder passwordEncoder, TokenService tokens) {
        DaoAuthenticationProvider provider = new DaoAuthenticationProvider(email -> users.findCredentials(email)
                .map(LoginAccount::new)
                .orElseThrow(() -> new UsernameNotFoundException("No account has this email")));
        provider.setPasswordEncoder(passwordEncoder);
        this.authenticationManager = new ProviderManager(provider);
        this.tokens = tokens;
    }

    /**
     * Verifies the credentials and issues an access token whose claims all come from the account.
     *
     * @throws InvalidCredentialsException if the email is unknown, the password is wrong or the
     *         account is disabled
     */
    AccessToken login(String email, String password) {
        // Malformed Unicode (an unpaired surrogate) can't be encoded as UTF-8 without loss, so BCrypt
        // would compare other bytes than those sent. Registration never accepts such a password.
        if (!PasswordPolicy.isWellFormed(password)) {
            log.info("Login rejected: the password isn't valid Unicode text");
            throw new InvalidCredentialsException();
        }
        if (PasswordPolicy.utf8Length(password) > MAX_PASSWORD_BYTES) {
            log.info("Login rejected: the password is longer than {} bytes", MAX_PASSWORD_BYTES);
            throw new InvalidCredentialsException();
        }

        Authentication authentication;
        try {
            authentication = authenticationManager.authenticate(
                    UsernamePasswordAuthenticationToken.unauthenticated(email, password));
        } catch (InternalAuthenticationServiceException lookupFailure) {
            // Looking the account up failed, because the database is down for example. That's a
            // server error, not a rejected login, so it mustn't become a 401. The cause is passed on
            // without the Spring Security wrapper, so the error handler treats it as unexpected.
            throw new IllegalStateException("Couldn't look up the account for a login", lookupFailure.getCause());
        } catch (AuthenticationException rejected) {
            // BadCredentialsException (unknown email or wrong password) or DisabledException.
            log.info("Login rejected: {}", rejected.getClass().getSimpleName());
            throw new InvalidCredentialsException();
        }

        UserCredentials account = ((LoginAccount) authentication.getPrincipal()).credentials();
        log.info("Login succeeded for user {}", account.userId());
        return tokens.issue(account.userId(), account.role());
    }
}

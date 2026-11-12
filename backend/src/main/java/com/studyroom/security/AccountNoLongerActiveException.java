package com.studyroom.security;

import org.springframework.security.oauth2.server.resource.InvalidBearerTokenException;

/**
 * The caller's account was disabled or deleted after its request was authenticated. An operation
 * that reads the account again under a row lock, as a booking does, throws it when the account it
 * finds is no longer active, so the change applies even to a request already under way.
 *
 * <p>It's answered exactly like a token whose account is no longer active: 401
 * {@code INVALID_ACCESS_TOKEN}, challenge {@code Bearer error="invalid_token"}. As an
 * {@code AuthenticationException}, {@code GlobalExceptionHandler} leaves it to Spring Security's
 * exception translation, which calls {@link ProblemAuthenticationEntryPoint}. Thrown inside a
 * transaction, it rolls that transaction back.
 */
public class AccountNoLongerActiveException extends InvalidBearerTokenException {

    /** @param userId the account's id, for the message, which is logged but never sent */
    public AccountNoLongerActiveException(long userId) {
        super("Account " + userId + " is no longer active");
    }
}

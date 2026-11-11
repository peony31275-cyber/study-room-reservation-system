package com.studyroom.auth;

import com.studyroom.common.error.ApplicationException;
import com.studyroom.common.error.ErrorCode;

/**
 * A rejected login: 401 {@code INVALID_CREDENTIALS}. It's the same answer whether the email is
 * unknown, the password is wrong or the account is disabled, so the response never reveals whether
 * an account exists.
 */
final class InvalidCredentialsException extends ApplicationException {

    static final String DETAIL = "The email address and password don't match an active account.";

    InvalidCredentialsException() {
        super(ErrorCode.INVALID_CREDENTIALS, DETAIL);
    }
}

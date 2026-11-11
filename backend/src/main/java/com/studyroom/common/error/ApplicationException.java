package com.studyroom.common.error;

import java.util.Objects;

/**
 * Base class of the exceptions application code throws to produce a specific API error. The
 * global exception handler turns each one into a problem response with the exception's
 * {@link ErrorCode}, that code's HTTP status, and the message as {@code detail}.
 *
 * <p><strong>The message goes to the client.</strong> Write it for API users, and never put
 * internal details in it, such as SQL, class names, other users' data or secrets.
 */
public abstract class ApplicationException extends RuntimeException {

    private final ErrorCode errorCode;

    protected ApplicationException(ErrorCode errorCode, String detail) {
        super(requireDetail(detail));
        this.errorCode = Objects.requireNonNull(errorCode, "errorCode must not be null");
    }

    public ErrorCode getErrorCode() {
        return errorCode;
    }

    /** The client-facing explanation, sent as the problem's {@code detail}. */
    public String getDetail() {
        return getMessage();
    }

    private static String requireDetail(String detail) {
        if (detail == null || detail.isBlank()) {
            throw new IllegalArgumentException("detail must not be blank");
        }
        return detail;
    }
}

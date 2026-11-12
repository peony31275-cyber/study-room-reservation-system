package com.studyroom.common.error;

import java.time.Duration;
import java.util.Objects;

/**
 * The request couldn't be completed for a transient reason, and nothing was changed: for example,
 * PostgreSQL kept aborting its transaction as a deadlock victim until the retries ran out. Results
 * in HTTP 503 with {@link ErrorCode#TEMPORARILY_UNAVAILABLE} and a {@code Retry-After} header.
 *
 * <p>It never stands for a business outcome. A booking that loses to a confirmed reservation gets
 * a 409, never this: this only says that the request wasn't decided at all.
 */
public class TemporarilyUnavailableException extends ApplicationException {

    private final Duration retryAfter;

    /**
     * @param retryAfter how long the client should wait before sending the request again; sent in
     *                   whole seconds, at least one
     * @param cause      the last failure, for the server's log; {@code null} if there's none
     */
    public TemporarilyUnavailableException(String detail, Duration retryAfter, Throwable cause) {
        super(ErrorCode.TEMPORARILY_UNAVAILABLE, detail);
        this.retryAfter = Objects.requireNonNull(retryAfter, "retryAfter must not be null");
        if (cause != null) {
            initCause(cause);
        }
    }

    /** The {@code Retry-After} value: whole seconds, rounded up, and at least 1. */
    public long retryAfterSeconds() {
        long seconds = retryAfter.toSeconds() + (retryAfter.toNanosPart() > 0 ? 1 : 0);
        return Math.max(1, seconds);
    }
}

package com.studyroom.common.error;

import org.springframework.http.HttpStatus;

/**
 * The request conflicts with the current state of the data, for example a room code that's
 * already taken. Results in HTTP 409 with {@link ErrorCode#RESOURCE_CONFLICT}, or a more specific
 * conflict code.
 */
public class ResourceConflictException extends ApplicationException {

    public ResourceConflictException(String detail) {
        this(ErrorCode.RESOURCE_CONFLICT, detail);
    }

    /** @param errorCode a specific conflict's code; its status must be 409 */
    public ResourceConflictException(ErrorCode errorCode, String detail) {
        super(requireConflict(errorCode), detail);
    }

    private static ErrorCode requireConflict(ErrorCode errorCode) {
        if (errorCode == null || errorCode.status() != HttpStatus.CONFLICT) {
            throw new IllegalArgumentException("A conflict needs a 409 error code, got " + errorCode);
        }
        return errorCode;
    }
}

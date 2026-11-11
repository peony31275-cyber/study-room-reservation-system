package com.studyroom.common.error;

/**
 * A well-formed request that breaks a business rule, for example opening hours that end before
 * they start. Results in HTTP 400 with {@link ErrorCode#BUSINESS_RULE_VIOLATION}, unless a more
 * specific client-error code is given.
 */
public class BusinessRuleViolationException extends ApplicationException {

    public BusinessRuleViolationException(String detail) {
        this(ErrorCode.BUSINESS_RULE_VIOLATION, detail);
    }

    /** @param errorCode a specific rule's code; its status must be a 4xx client error */
    public BusinessRuleViolationException(ErrorCode errorCode, String detail) {
        super(requireClientError(errorCode), detail);
    }

    private static ErrorCode requireClientError(ErrorCode errorCode) {
        if (errorCode == null || !errorCode.status().is4xxClientError()) {
            throw new IllegalArgumentException("A business rule violation needs a 4xx error code, got " + errorCode);
        }
        return errorCode;
    }
}

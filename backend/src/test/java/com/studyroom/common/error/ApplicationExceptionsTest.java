package com.studyroom.common.error;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpStatus;

/** The application exceptions carry a code whose status matches their meaning. */
class ApplicationExceptionsTest {

    @Test
    void resourceNotFoundHasItsCodeAndAReadableDetail() {
        ResourceNotFoundException exception = ResourceNotFoundException.of("Room", 42);

        assertThat(exception.getErrorCode()).isEqualTo(ErrorCode.RESOURCE_NOT_FOUND);
        assertThat(exception.getErrorCode().status()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(exception.getDetail()).isEqualTo("Room 42 was not found.");
    }

    @Test
    void businessRuleViolationDefaultsToBadRequestAndAcceptsOtherClientErrorCodes() {
        assertThat(new BusinessRuleViolationException("A room can't close before it opens.").getErrorCode())
                .isEqualTo(ErrorCode.BUSINESS_RULE_VIOLATION);
        assertThat(new BusinessRuleViolationException(ErrorCode.INVALID_PARAMETER, "Bad parameter.").getErrorCode())
                .isEqualTo(ErrorCode.INVALID_PARAMETER);

        assertThatIllegalArgumentException()
                .isThrownBy(() -> new BusinessRuleViolationException(ErrorCode.INTERNAL_SERVER_ERROR, "Not a client error."));
    }

    @Test
    void conflictsRequireACodeWithStatus409() {
        assertThat(new ResourceConflictException("Already taken.").getErrorCode()).isEqualTo(ErrorCode.RESOURCE_CONFLICT);
        assertThat(new ResourceConflictException(ErrorCode.DUPLICATE_EMAIL, "Already registered.").getErrorCode())
                .isEqualTo(ErrorCode.DUPLICATE_EMAIL);

        assertThatIllegalArgumentException()
                .isThrownBy(() -> new ResourceConflictException(ErrorCode.VALIDATION_FAILED, "Not a conflict."));
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = "   ")
    void theDetailSentToClientsMustNotBeBlank(String detail) {
        assertThatIllegalArgumentException().isThrownBy(() -> new ResourceNotFoundException(detail));
    }
}

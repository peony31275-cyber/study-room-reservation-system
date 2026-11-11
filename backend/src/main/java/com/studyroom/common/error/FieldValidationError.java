package com.studyroom.common.error;

import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;
import org.springframework.context.MessageSourceResolvable;
import org.springframework.core.MethodParameter;
import org.springframework.validation.BindingResult;
import org.springframework.validation.FieldError;
import org.springframework.validation.method.ParameterValidationResult;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.method.annotation.HandlerMethodValidationException;

/**
 * One entry of the {@code fieldErrors} member of a {@code VALIDATION_FAILED} problem: which field
 * or parameter is invalid, and why. Entries are sorted by field.
 *
 * <p>The rejected value is never included, so a mistyped password can't end up in a response.
 * Binding failures, such as text sent for a number, get a generic message instead of the
 * converter's, which would name Java types and echo the input.
 */
public record FieldValidationError(String field, String message) {

    static final String INVALID_VALUE_MESSAGE = "has an invalid value";

    private static final Comparator<FieldValidationError> BY_FIELD =
            Comparator.comparing(FieldValidationError::field).thenComparing(FieldValidationError::message);

    /** The errors of a validated request body or form object. */
    static List<FieldValidationError> from(BindingResult result) {
        Stream<FieldValidationError> fieldErrors = result.getFieldErrors().stream().map(FieldValidationError::of);
        Stream<FieldValidationError> objectErrors = result.getGlobalErrors().stream()
                .map(error -> new FieldValidationError(error.getObjectName(), messageOf(error)));
        return Stream.concat(fieldErrors, objectErrors).sorted(BY_FIELD).toList();
    }

    /** The errors of validated method parameters, for example {@code @RequestParam @Min(1) int size}. */
    static List<FieldValidationError> from(HandlerMethodValidationException exception) {
        return exception.getParameterValidationResults().stream()
                .flatMap(result -> result.getResolvableErrors().stream().map(error -> of(result, error)))
                .sorted(BY_FIELD)
                .toList();
    }

    private static FieldValidationError of(FieldError error) {
        return new FieldValidationError(error.getField(), error.isBindingFailure() ? INVALID_VALUE_MESSAGE : messageOf(error));
    }

    private static FieldValidationError of(ParameterValidationResult result, MessageSourceResolvable error) {
        if (error instanceof FieldError fieldError) {
            return of(fieldError);
        }
        return new FieldValidationError(parameterName(result), messageOf(error));
    }

    /** The name the client used: the request parameter, path variable or header name. */
    private static String parameterName(ParameterValidationResult result) {
        MethodParameter parameter = result.getMethodParameter();
        String name = requestName(parameter);
        if (result.getContainerIndex() != null) {
            return name + "[" + result.getContainerIndex() + "]";
        }
        if (result.getContainerKey() != null) {
            return name + "[" + result.getContainerKey() + "]";
        }
        return name;
    }

    private static String requestName(MethodParameter parameter) {
        RequestParam requestParam = parameter.getParameterAnnotation(RequestParam.class);
        if (requestParam != null) {
            return firstNonEmpty(requestParam.name(), requestParam.value(), parameter);
        }
        PathVariable pathVariable = parameter.getParameterAnnotation(PathVariable.class);
        if (pathVariable != null) {
            return firstNonEmpty(pathVariable.name(), pathVariable.value(), parameter);
        }
        RequestHeader requestHeader = parameter.getParameterAnnotation(RequestHeader.class);
        if (requestHeader != null) {
            return firstNonEmpty(requestHeader.name(), requestHeader.value(), parameter);
        }
        return javaName(parameter);
    }

    private static String firstNonEmpty(String name, String value, MethodParameter parameter) {
        if (!name.isEmpty()) {
            return name;
        }
        return value.isEmpty() ? javaName(parameter) : value;
    }

    private static String javaName(MethodParameter parameter) {
        String name = parameter.getParameterName();
        return name != null ? name : "argument" + parameter.getParameterIndex();
    }

    private static String messageOf(MessageSourceResolvable error) {
        String message = error.getDefaultMessage();
        return message == null || message.isBlank() ? INVALID_VALUE_MESSAGE : message;
    }
}

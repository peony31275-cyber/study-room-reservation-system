package com.studyroom.common.error;

import static java.util.Map.entry;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.Arrays;
import java.util.Map;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.http.HttpStatusCode;

/** Error codes are part of the API contract. */
class ErrorCodeTest {

    /**
     * Clients switch on these names. This list may only grow: adding a code means adding it here,
     * but an existing entry must never change.
     */
    @Test
    void errorCodesAndTheirStatusesAreStable() {
        Map<String, Integer> codes = Arrays.stream(ErrorCode.values())
                .collect(Collectors.toMap(Enum::name, code -> code.status().value()));

        assertThat(codes).containsExactlyInAnyOrderEntriesOf(Map.ofEntries(
                entry("VALIDATION_FAILED", 400),
                entry("MALFORMED_REQUEST", 400),
                entry("INVALID_PARAMETER", 400),
                entry("BUSINESS_RULE_VIOLATION", 400),
                entry("DATA_INTEGRITY_VIOLATION", 400),
                entry("INVALID_REQUEST", 400),
                entry("INVALID_TIME_RANGE", 400),
                entry("RESERVATION_TOO_LONG", 400),
                entry("START_TIME_IN_PAST", 400),
                entry("BEYOND_BOOKING_HORIZON", 400),
                entry("OUTSIDE_OPENING_HOURS", 400),
                entry("AUTHENTICATION_REQUIRED", 401),
                entry("INVALID_ACCESS_TOKEN", 401),
                entry("INVALID_CREDENTIALS", 401),
                entry("ACCESS_DENIED", 403),
                entry("RESOURCE_NOT_FOUND", 404),
                entry("METHOD_NOT_ALLOWED", 405),
                entry("NOT_ACCEPTABLE", 406),
                entry("UNSUPPORTED_MEDIA_TYPE", 415),
                entry("RESOURCE_CONFLICT", 409),
                entry("DUPLICATE_EMAIL", 409),
                entry("DUPLICATE_ROOM_CODE", 409),
                entry("DUPLICATE_SEAT_LABEL", 409),
                entry("OPTIMISTIC_LOCK_CONFLICT", 409),
                entry("SEAT_ALREADY_RESERVED", 409),
                entry("OVERLAPPING_RESERVATION", 409),
                entry("RESERVATION_LIMIT_REACHED", 409),
                entry("RESERVATION_NOT_CANCELLABLE", 409),
                entry("CANCELLATION_DEADLINE_PASSED", 409),
                entry("ROOM_HAS_ACTIVE_RESERVATIONS", 409),
                entry("SEAT_HAS_ACTIVE_RESERVATIONS", 409),
                entry("OPENING_HOURS_CONFLICT", 409),
                entry("CHECK_IN_TOO_EARLY", 409),
                entry("CHECK_IN_TOO_LATE", 409),
                entry("INVALID_STATUS_TRANSITION", 409),
                entry("INTERNAL_SERVER_ERROR", 500),
                entry("TEMPORARILY_UNAVAILABLE", 503),
                entry("SERVER_BUSY", 503)));
    }

    @ParameterizedTest
    @CsvSource({
            "400, INVALID_PARAMETER",
            "401, AUTHENTICATION_REQUIRED",
            "403, ACCESS_DENIED",
            "404, RESOURCE_NOT_FOUND",
            "405, METHOD_NOT_ALLOWED",
            "406, NOT_ACCEPTABLE",
            "409, RESOURCE_CONFLICT",
            "415, UNSUPPORTED_MEDIA_TYPE",
            "413, INVALID_REQUEST",
            "422, INVALID_REQUEST",
            "500, INTERNAL_SERVER_ERROR",
            "503, INTERNAL_SERVER_ERROR"})
    void statusesRaisedByTheFrameworkMapToCodes(int status, ErrorCode expected) {
        assertThat(ErrorCode.forStatus(HttpStatusCode.valueOf(status))).isEqualTo(expected);
    }
}

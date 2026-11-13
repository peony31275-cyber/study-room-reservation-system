package com.studyroom.common.error;

import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;

/**
 * Stable, machine-readable error codes, sent as the {@code code} member of every problem response.
 *
 * <p>Clients may switch on these names, so they're part of the API contract: never rename or
 * remove one, only add new ones. Each code belongs to one HTTP status, except the two fallbacks,
 * which keep the status Spring MVC chose: {@link #INVALID_REQUEST} for rarer client errors (such as
 * 413) and {@link #INTERNAL_SERVER_ERROR} for any other server error (such as a 503 the framework
 * raises itself).
 */
public enum ErrorCode {

    // ---- 400 Bad Request ----

    /** The request body or parameters failed validation; see the {@code fieldErrors} member. */
    VALIDATION_FAILED(HttpStatus.BAD_REQUEST),
    /** The request body is missing, isn't valid JSON, or doesn't match the expected structure. */
    MALFORMED_REQUEST(HttpStatus.BAD_REQUEST),
    /** A query, path or header parameter is missing or has the wrong type. */
    INVALID_PARAMETER(HttpStatus.BAD_REQUEST),
    /** A well-formed request that breaks a business rule. */
    BUSINESS_RULE_VIOLATION(HttpStatus.BAD_REQUEST),
    /** The database rejected the data with a rule (such as a check constraint) that has no more specific code. */
    DATA_INTEGRITY_VIOLATION(HttpStatus.BAD_REQUEST),
    /** Any other client error; the HTTP status tells which. */
    INVALID_REQUEST(HttpStatus.BAD_REQUEST),
    /**
     * A time interval that can't be booked as given: its end isn't after its start, or one of its
     * times isn't on the booking slot grid of the library's time zone (such as 10:00 or 10:30).
     * Also a time filter whose {@code to} isn't after its {@code from}.
     */
    INVALID_TIME_RANGE(HttpStatus.BAD_REQUEST),
    /** The interval is longer than the longest reservation the booking rules allow. */
    RESERVATION_TOO_LONG(HttpStatus.BAD_REQUEST),
    /** The interval starts before the current time. */
    START_TIME_IN_PAST(HttpStatus.BAD_REQUEST),
    /** The interval starts further ahead than reservations may be made. */
    BEYOND_BOOKING_HORIZON(HttpStatus.BAD_REQUEST),
    /** The interval doesn't lie within the room's opening hours of a single day. */
    OUTSIDE_OPENING_HOURS(HttpStatus.BAD_REQUEST),

    // ---- 401 Unauthorized, 403 Forbidden ----

    /** The request needs an access token and carries none. */
    AUTHENTICATION_REQUIRED(HttpStatus.UNAUTHORIZED),
    /**
     * The access token is malformed, expired, or wasn't issued by this service, or its account has
     * since been deleted or disabled.
     */
    INVALID_ACCESS_TOKEN(HttpStatus.UNAUTHORIZED),
    /** The email address and password of a login don't match an active account. */
    INVALID_CREDENTIALS(HttpStatus.UNAUTHORIZED),
    /** The authenticated account's role doesn't allow the request. */
    ACCESS_DENIED(HttpStatus.FORBIDDEN),

    // ---- 404, 405, 406, 415 ----

    /** The resource, or the URL itself, doesn't exist. */
    RESOURCE_NOT_FOUND(HttpStatus.NOT_FOUND),
    METHOD_NOT_ALLOWED(HttpStatus.METHOD_NOT_ALLOWED),
    NOT_ACCEPTABLE(HttpStatus.NOT_ACCEPTABLE),
    UNSUPPORTED_MEDIA_TYPE(HttpStatus.UNSUPPORTED_MEDIA_TYPE),

    // ---- 409 Conflict ----

    /** The request conflicts with the current state of the data. */
    RESOURCE_CONFLICT(HttpStatus.CONFLICT),
    DUPLICATE_EMAIL(HttpStatus.CONFLICT),
    DUPLICATE_ROOM_CODE(HttpStatus.CONFLICT),
    DUPLICATE_SEAT_LABEL(HttpStatus.CONFLICT),
    /** The resource was changed by someone else since the client read it (stale version). */
    OPTIMISTIC_LOCK_CONFLICT(HttpStatus.CONFLICT),
    /** The seat already has an active reservation (confirmed or checked in) for an overlapping time. */
    SEAT_ALREADY_RESERVED(HttpStatus.CONFLICT),
    /** The student already holds an active reservation for an overlapping time, on whichever seat. */
    OVERLAPPING_RESERVATION(HttpStatus.CONFLICT),
    /** The student already holds as many upcoming reservations as the booking rules allow. */
    RESERVATION_LIMIT_REACHED(HttpStatus.CONFLICT),
    /** The reservation's status, or its end having passed, doesn't allow it to be cancelled. */
    RESERVATION_NOT_CANCELLABLE(HttpStatus.CONFLICT),
    /** Too close to the reservation's start for its owner to cancel it. */
    CANCELLATION_DEADLINE_PASSED(HttpStatus.CONFLICT),
    /** The room can't be deactivated while it has confirmed or checked-in reservations that haven't ended. */
    ROOM_HAS_ACTIVE_RESERVATIONS(HttpStatus.CONFLICT),
    /** The seat can't be retired while it has confirmed or checked-in reservations that haven't ended. */
    SEAT_HAS_ACTIVE_RESERVATIONS(HttpStatus.CONFLICT),
    /**
     * The room's new opening hours would leave out confirmed or checked-in reservations that haven't
     * ended: one would start before the new opening time or end after the new closing time.
     */
    OPENING_HOURS_CONFLICT(HttpStatus.CONFLICT),
    /**
     * Too early to check in: the reservation's check-in window hasn't opened yet. It opens a set
     * time before the start ({@code studyroom.booking.check-in.opens-before}).
     */
    CHECK_IN_TOO_EARLY(HttpStatus.CONFLICT),
    /**
     * Too late to check in: the reservation's check-in window closed a set time after the start
     * ({@code studyroom.booking.check-in.closes-after}), or the reservation has ended.
     */
    CHECK_IN_TOO_LATE(HttpStatus.CONFLICT),
    /**
     * The reservation's status doesn't allow the change asked for: only a {@code CONFIRMED}
     * reservation can be checked in to, not one already checked in, cancelled, completed or a no-show.
     */
    INVALID_STATUS_TRANSITION(HttpStatus.CONFLICT),

    // ---- 500 Internal Server Error, 503 Service Unavailable ----

    /** Something failed on the server. Details are logged, never returned. */
    INTERNAL_SERVER_ERROR(HttpStatus.INTERNAL_SERVER_ERROR),
    /**
     * PostgreSQL aborted the request's transaction for a transient reason, such as a deadlock or a
     * lock it waited for too long, and nothing was changed. The request may be sent again; the
     * {@code Retry-After} header says when.
     */
    TEMPORARILY_UNAVAILABLE(HttpStatus.SERVICE_UNAVAILABLE),
    /**
     * The server was too busy to take the request on: no database connection became free in time,
     * because every connection of the pool was in use. The request wasn't carried out, and nothing
     * was changed. It may be sent again; the {@code Retry-After} header says when. A database that
     * can't be reached at all is a different matter, and an {@link #INTERNAL_SERVER_ERROR}.
     */
    SERVER_BUSY(HttpStatus.SERVICE_UNAVAILABLE);

    private final HttpStatus status;

    ErrorCode(HttpStatus status) {
        this.status = status;
    }

    /** The HTTP status a response with this code carries. */
    public HttpStatus status() {
        return status;
    }

    /** The code for an error the web framework raised with nothing but a status to go on. */
    static ErrorCode forStatus(HttpStatusCode status) {
        return switch (status.value()) {
            case 400 -> INVALID_PARAMETER;
            case 401 -> AUTHENTICATION_REQUIRED;
            case 403 -> ACCESS_DENIED;
            case 404 -> RESOURCE_NOT_FOUND;
            case 405 -> METHOD_NOT_ALLOWED;
            case 406 -> NOT_ACCEPTABLE;
            case 409 -> RESOURCE_CONFLICT;
            case 415 -> UNSUPPORTED_MEDIA_TYPE;
            default -> status.is5xxServerError() ? INTERNAL_SERVER_ERROR : INVALID_REQUEST;
        };
    }
}

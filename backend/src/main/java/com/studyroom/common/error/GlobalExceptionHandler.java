package com.studyroom.common.error;

import jakarta.persistence.OptimisticLockException;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.TypeMismatchException;
import org.springframework.context.i18n.LocaleContextHolder;
import org.springframework.core.ResolvableType;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.AuthenticationException;
import org.springframework.util.ClassUtils;
import org.springframework.web.ErrorResponse;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.ServletWebRequest;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.method.annotation.HandlerMethodValidationException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;
import org.springframework.web.servlet.resource.NoResourceFoundException;
import tools.jackson.core.JacksonException;
import tools.jackson.core.exc.InputCoercionException;
import tools.jackson.databind.exc.MismatchedInputException;
import tools.jackson.databind.exc.UnrecognizedPropertyException;

/**
 * Turns every exception raised while handling an API request into an RFC 9457 problem response,
 * always served as {@code application/problem+json} (see {@link ProblemDetailFactory}).
 *
 * <p>Responses never contain stack traces, SQL, constraint names, rejected values or other
 * internals. Unexpected errors are logged on the server with their stack trace. Expected client
 * errors are logged at debug level only.
 *
 * <ul>
 *   <li>{@link ApplicationException}s become their own code and status. A
 *       {@link TemporarilyUnavailableException} also gets a {@code Retry-After} header.</li>
 *   <li>Optimistic-locking failures become 409 {@code OPTIMISTIC_LOCK_CONFLICT}.</li>
 *   <li>Transactions PostgreSQL aborted for a transient reason, such as a deadlock, become 503
 *       {@code TEMPORARILY_UNAVAILABLE}: nothing was changed, and the request may be sent again.</li>
 *   <li>A request that found no free database connection in time, because the pool was exhausted,
 *       becomes 503 {@code SERVER_BUSY} ({@link ConnectionPoolExhaustion}). A database that can't be
 *       reached at all remains an unexpected error.</li>
 *   <li>Database integrity errors are classified by {@link DatabaseErrorTranslator}.</li>
 *   <li>Spring MVC's own exceptions (validation, malformed JSON, wrong method, unknown URL and so
 *       on) are handled by the {@link ResponseEntityExceptionHandler} base class. This class
 *       refines their messages and adds the API's members in
 *       {@link #handleExceptionInternal handleExceptionInternal}.</li>
 *   <li>Anything else becomes a generic 500.</li>
 * </ul>
 *
 * <p>{@link Error}s, such as {@code OutOfMemoryError}, are deliberately not handled: they propagate
 * to the servlet container (see {@link #handleUnexpectedException handleUnexpectedException}).
 */
@RestControllerAdvice
public class GlobalExceptionHandler extends ResponseEntityExceptionHandler {

    static final String VALIDATION_FAILED_DETAIL = "Request validation failed.";
    static final String MALFORMED_REQUEST_DETAIL = "The request body is missing or isn't valid JSON.";
    static final String UNKNOWN_MEMBER_DETAIL = "The request body has a field that isn't recognized.";
    static final String NOT_FOUND_DETAIL = "No resource exists at this path.";
    static final String OPTIMISTIC_LOCK_DETAIL =
            "The resource was changed by someone else in the meantime. Reload it and try again.";
    static final String TRANSIENT_FAILURE_DETAIL =
            "The database was busy with conflicting requests, and nothing was changed. Try again in a moment.";
    /** How long a client is asked to wait after a transient database failure, in seconds. */
    static final long TRANSIENT_FAILURE_RETRY_AFTER_SECONDS = 1;
    /**
     * The detail of every {@link ErrorCode#SERVER_BUSY} problem, wherever it's written: here, and in
     * the security filter chain when the access token's account can't be read for the same reason.
     */
    public static final String SERVER_BUSY_DETAIL =
            "The server is too busy to handle the request right now, and nothing was changed. Try again in a moment.";
    /**
     * How long a client is asked to wait when no database connection became free, in seconds: a bit
     * longer than after a transient failure, because an exhausted pool means sustained load, which
     * clients retrying at once would only prolong.
     */
    public static final long SERVER_BUSY_RETRY_AFTER_SECONDS = 2;
    /**
     * The detail of every 500 problem, wherever it's written: here, and in the security filter chain
     * when an access token can't be checked.
     */
    public static final String UNEXPECTED_DETAIL = "An unexpected error occurred.";

    /**
     * A member name that may be quoted back to the client: letters, digits and underscores, at most
     * 64 characters, as every member of this API is named.
     */
    private static final Pattern QUOTABLE_MEMBER_NAME = Pattern.compile("[A-Za-z_][A-Za-z0-9_]{0,63}");

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    private final ProblemDetailFactory problems;
    private final DatabaseErrorTranslator databaseErrors = new DatabaseErrorTranslator();

    public GlobalExceptionHandler(Clock clock) {
        this.problems = new ProblemDetailFactory(clock);
    }

    // ---- Exceptions thrown by application code ----

    @ExceptionHandler(ApplicationException.class)
    public ResponseEntity<ProblemDetail> handleApplicationException(
            ApplicationException exception, HttpServletRequest request) {
        log.debug("{} {} rejected with {}", request.getMethod(), request.getRequestURI(), exception.getErrorCode());
        return respond(problems.create(exception.getErrorCode(), exception.getDetail(), request.getRequestURI()));
    }

    /** Like any application exception, plus the {@code Retry-After} header a 503 should carry. */
    @ExceptionHandler(TemporarilyUnavailableException.class)
    public ResponseEntity<ProblemDetail> handleTemporarilyUnavailable(
            TemporarilyUnavailableException exception, HttpServletRequest request) {
        // Whatever gave up has logged the failures already, at WARN.
        log.debug("{} {} answered 503: {}", request.getMethod(), request.getRequestURI(), exception.getErrorCode());
        return respondLater(problems.create(exception.getErrorCode(), exception.getDetail(), request.getRequestURI()),
                exception.retryAfterSeconds());
    }

    // ---- Persistence ----

    /**
     * A transaction PostgreSQL aborted for a transient reason that nothing retried: a deadlock
     * ({@code 40P01}), a serialization failure ({@code 40001}) or a lock it couldn't get
     * ({@code 55P03}). Spring raises all three as {@link PessimisticLockingFailureException}. The
     * transaction was rolled back, so nothing changed, and the request may simply be sent again,
     * which a 500 wouldn't say. Bookings retry these themselves before giving up with a
     * {@link TemporarilyUnavailableException}; anything else gets here at the first one.
     */
    @ExceptionHandler(PessimisticLockingFailureException.class)
    public ResponseEntity<ProblemDetail> handlePessimisticLockingFailure(
            PessimisticLockingFailureException exception, HttpServletRequest request) {
        log.warn("{} {} was aborted by PostgreSQL for a transient reason: SQLSTATE={}", request.getMethod(),
                request.getRequestURI(), DatabaseErrorTranslator.sqlStateOf(exception).orElse(null));
        return respondLater(problems.create(ErrorCode.TEMPORARILY_UNAVAILABLE, TRANSIENT_FAILURE_DETAIL,
                request.getRequestURI()), TRANSIENT_FAILURE_RETRY_AFTER_SECONDS);
    }

    /** Spring translates Hibernate's stale-version errors; the raw JPA exception is covered just in case. */
    @ExceptionHandler({OptimisticLockingFailureException.class, OptimisticLockException.class})
    public ResponseEntity<ProblemDetail> handleOptimisticLockingFailure(Exception exception, HttpServletRequest request) {
        log.debug("{} {} lost an optimistic-locking race ({})",
                request.getMethod(), request.getRequestURI(), exception.getClass().getSimpleName());
        return respond(problems.create(ErrorCode.OPTIMISTIC_LOCK_CONFLICT, OPTIMISTIC_LOCK_DETAIL, request.getRequestURI()));
    }

    @ExceptionHandler(DataIntegrityViolationException.class)
    public ResponseEntity<ProblemDetail> handleDataIntegrityViolation(
            DataIntegrityViolationException exception, HttpServletRequest request) {
        DatabaseErrorTranslator.Translation translation = databaseErrors.translate(exception);
        if (translation.recognized()) {
            log.debug("{} {} rejected by constraint {} ({})", request.getMethod(), request.getRequestURI(),
                    translation.constraint(), translation.code());
        } else {
            // Values are deliberately not logged: the database message can contain personal data.
            log.warn("{} {} violated a database rule without a specific API error: SQLSTATE={}, constraint={}",
                    request.getMethod(), request.getRequestURI(), translation.sqlState(), translation.constraint());
        }
        return respond(problems.create(translation.code(), translation.detail(), request.getRequestURI()));
    }

    // ---- Anything else ----

    /**
     * The catch-all for unexpected exceptions. One kind isn't unexpected at all: a request that
     * waited {@code spring.datasource.hikari.connection-timeout} for a database connection without
     * getting one, because every connection of the pool was in use. It surfaces wrapped in whatever
     * asked for the connection (a transaction that couldn't begin, a JDBC call), so it's recognized
     * here by its cause ({@link ConnectionPoolExhaustion}) and answered with 503
     * {@code SERVER_BUSY} and a {@code Retry-After} header. Nothing was changed: the connection is
     * what every write needs first. A database that can't be reached is still an unexpected error.
     *
     * <p>Two kinds are declined by rethrowing them, which tells Spring that this handler doesn't
     * apply:
     *
     * <ul>
     *   <li><strong>Fatal JVM errors.</strong> Spring MVC wraps an {@link Error} thrown by a
     *       controller (such as {@code OutOfMemoryError} or {@code StackOverflowError}) in a
     *       {@code ServletException}, which would otherwise land here and become an ordinary 500.
     *       Declined, the error propagates to the servlet container, which logs it, and Spring
     *       Boot's fallback error response (configured to reveal no internals) answers.</li>
     *   <li><strong>Spring Security's {@link AuthenticationException} and
     *       {@link AccessDeniedException}</strong>, thrown for example by {@code @PreAuthorize}.
     *       Declined, they reach Spring Security's exception translation, which answers 401 for an
     *       anonymous request and 403 for an authenticated one, in this API's problem format.</li>
     * </ul>
     */
    @ExceptionHandler(Exception.class)
    public ResponseEntity<ProblemDetail> handleUnexpectedException(Exception exception, HttpServletRequest request)
            throws Exception {
        if (causedByError(exception)
                || exception instanceof AuthenticationException
                || exception instanceof AccessDeniedException) {
            throw exception;
        }
        if (ConnectionPoolExhaustion.causedBy(exception)) {
            // Expected under overload, so no stack trace: the pool's own metrics tell the rest.
            log.warn("{} {} got no database connection in time: the connection pool is exhausted",
                    request.getMethod(), request.getRequestURI());
            return respondLater(problems.create(ErrorCode.SERVER_BUSY, SERVER_BUSY_DETAIL, request.getRequestURI()),
                    SERVER_BUSY_RETRY_AFTER_SECONDS);
        }
        log.error("Unexpected error while handling {} {}", request.getMethod(), request.getRequestURI(), exception);
        return respond(problems.create(ErrorCode.INTERNAL_SERVER_ERROR, UNEXPECTED_DETAIL, request.getRequestURI()));
    }

    // ---- Spring MVC exceptions: refined messages and field errors ----

    @Override
    protected ResponseEntity<Object> handleMethodArgumentNotValid(
            MethodArgumentNotValidException exception, HttpHeaders headers, HttpStatusCode status, WebRequest request) {
        ProblemDetail problem = problems.create(ErrorCode.VALIDATION_FAILED, status, VALIDATION_FAILED_DETAIL, path(request));
        problem.setProperty(ProblemDetailFactory.FIELD_ERRORS, FieldValidationError.from(exception.getBindingResult()));
        return handleExceptionInternal(exception, problem, headers, status, request);
    }

    @Override
    protected ResponseEntity<Object> handleHandlerMethodValidationException(
            HandlerMethodValidationException exception, HttpHeaders headers, HttpStatusCode status, WebRequest request) {
        ProblemDetail problem = problems.create(ErrorCode.VALIDATION_FAILED, status, VALIDATION_FAILED_DETAIL, path(request));
        problem.setProperty(ProblemDetailFactory.FIELD_ERRORS, FieldValidationError.from(exception));
        return handleExceptionInternal(exception, problem, headers, status, request);
    }

    /**
     * Spring's own detail, "Failed to read request", doesn't tell the client what's wrong. When the
     * body is valid JSON but a member doesn't fit the request, the detail names that member, never its
     * value ({@link #invalidMember}): a member the request doesn't have (request bodies are read
     * strictly, see {@code application.yml}), or one with a value of the wrong type, such as text for
     * a number or an unknown enum constant. Anything else gets the generic
     * {@link #MALFORMED_REQUEST_DETAIL}.
     */
    @Override
    protected ResponseEntity<Object> handleHttpMessageNotReadable(
            HttpMessageNotReadableException exception, HttpHeaders headers, HttpStatusCode status, WebRequest request) {
        String detail = invalidMember(exception).orElse(MALFORMED_REQUEST_DETAIL);
        ProblemDetail problem = problems.create(ErrorCode.MALFORMED_REQUEST, status, detail, path(request));
        return handleExceptionInternal(exception, problem, headers, status, request);
    }

    /** Spring's own detail echoes the rejected value and doesn't say which type was expected. */
    @Override
    protected ResponseEntity<Object> handleTypeMismatch(
            TypeMismatchException exception, HttpHeaders headers, HttpStatusCode status, WebRequest request) {
        String detail = "Parameter '" + exception.getPropertyName() + "' must be " + describe(valueType(exception)) + ".";
        ProblemDetail problem = problems.create(ErrorCode.INVALID_PARAMETER, status, detail, path(request));
        return handleExceptionInternal(exception, problem, headers, status, request);
    }

    /** Spring's own message talks about "static resources", which means nothing to API clients. */
    @Override
    protected ResponseEntity<Object> handleNoResourceFoundException(
            NoResourceFoundException exception, HttpHeaders headers, HttpStatusCode status, WebRequest request) {
        ProblemDetail problem = problems.create(ErrorCode.RESOURCE_NOT_FOUND, status, NOT_FOUND_DETAIL, path(request));
        return handleExceptionInternal(exception, problem, headers, status, request);
    }

    /**
     * Every response built by the base class passes through here, including those built above. It
     * adds the API's members, replaces the detail of server errors with a generic one, and sets
     * the content type to {@code application/problem+json} whatever the client's Accept header.
     */
    @Override
    protected ResponseEntity<Object> handleExceptionInternal(
            Exception exception, Object body, HttpHeaders headers, HttpStatusCode status, WebRequest request) {
        Object resolvedBody = body;
        if (resolvedBody == null && exception instanceof ErrorResponse errorResponse) {
            resolvedBody = errorResponse.updateAndGetBody(getMessageSource(), LocaleContextHolder.getLocale());
        }
        ProblemDetail problem = resolvedBody instanceof ProblemDetail detail ? detail : ProblemDetail.forStatus(status);

        if (status.is5xxServerError()) {
            log.error("Request to {} failed with HTTP {}", path(request), status.value(), exception);
            problem.setDetail(UNEXPECTED_DETAIL);
        } else {
            log.debug("Request to {} rejected with HTTP {} ({})",
                    path(request), status.value(), exception.getClass().getSimpleName());
        }
        problems.complete(problem, ErrorCode.forStatus(status), path(request));

        HttpHeaders problemHeaders = HttpHeaders.copyOf(headers);
        problemHeaders.setContentType(MediaType.APPLICATION_PROBLEM_JSON);
        return super.handleExceptionInternal(exception, problem, problemHeaders, status, request);
    }

    private static ResponseEntity<ProblemDetail> respond(ProblemDetail problem) {
        return ResponseEntity.status(problem.getStatus())
                .contentType(MediaType.APPLICATION_PROBLEM_JSON)
                .body(problem);
    }

    /** A problem the client may send again after {@code retryAfterSeconds}. */
    private static ResponseEntity<ProblemDetail> respondLater(ProblemDetail problem, long retryAfterSeconds) {
        return ResponseEntity.status(problem.getStatus())
                .header(HttpHeaders.RETRY_AFTER, Long.toString(retryAfterSeconds))
                .contentType(MediaType.APPLICATION_PROBLEM_JSON)
                .body(problem);
    }

    private static String path(WebRequest request) {
        return request instanceof ServletWebRequest servletRequest ? servletRequest.getRequest().getRequestURI() : null;
    }

    /** Whether the exception is, or was caused by, an {@link Error}. Guards against cyclic cause chains. */
    private static boolean causedByError(Throwable exception) {
        Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Throwable current = exception; current != null && seen.add(current); current = current.getCause()) {
            if (current instanceof Error) {
                return true;
            }
        }
        return false;
    }

    /**
     * The type each value of the parameter must have. For a parameter that takes several values,
     * such as {@code List<Amenity> amenity}, that's the element type, not the collection's.
     */
    private static Class<?> valueType(TypeMismatchException exception) {
        if (exception instanceof MethodArgumentTypeMismatchException mismatch) {
            ResolvableType parameterType = ResolvableType.forMethodParameter(mismatch.getParameter());
            ResolvableType elementType = parameterType.isArray()
                    ? parameterType.getComponentType()
                    : parameterType.asCollection().getGeneric(0);
            Class<?> element = elementType.resolve();
            if (element != null) {
                return element;
            }
        }
        return exception.getRequiredType();
    }

    /**
     * Describes a JSON member that doesn't fit the request, if Jackson's error says which member it
     * was. The member's path is built from the property names and array indexes Jackson recorded.
     *
     * <ul>
     *   <li><strong>A member the request doesn't have:</strong> {@code Field 'nam' isn't
     *       recognized.} Its name is the client's own, so it's quoted only if it looks like a member
     *       name ({@link #unknownMember}).</li>
     *   <li><strong>A value of the wrong type:</strong> {@code Field 'openingHours.opensAt' must be a
     *       time (HH:mm).} Such a member is one the request declares, so its path consists of this
     *       API's own names.</li>
     * </ul>
     */
    private static Optional<String> invalidMember(Throwable exception) {
        Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Throwable current = exception; current != null && seen.add(current); current = current.getCause()) {
            // Checked first: an unknown member is a MismatchedInputException too.
            if (current instanceof UnrecognizedPropertyException unknown) {
                return Optional.of(unknownMember(unknown));
            }
            if (current instanceof MismatchedInputException mismatch) {
                return memberPath(mismatch).map(member ->
                        "Field '" + member + "' must be " + describeMember(mismatch.getTargetType()) + ".");
            }
            if (current instanceof InputCoercionException coercion) {
                return memberPath(coercion).map(member -> "Field '" + member + "' is out of range.");
            }
        }
        return Optional.empty();
    }

    /**
     * Names a member the request doesn't have, such as {@code seats[1].lable}. The parent members on
     * its path are the request's own, but the last name is whatever the client sent. A path is
     * quoted only if every name on it is {@linkplain #QUOTABLE_MEMBER_NAME an ordinary member name},
     * so an overlong name, or one with control characters or markup, is never repeated. That never
     * happens by mistake, and the generic {@link #UNKNOWN_MEMBER_DETAIL} serves it well enough.
     */
    private static String unknownMember(UnrecognizedPropertyException exception) {
        boolean quotable = exception.getPropertyName() != null && exception.getPath().stream()
                .map(JacksonException.Reference::getPropertyName)
                .filter(Objects::nonNull)
                .allMatch(name -> QUOTABLE_MEMBER_NAME.matcher(name).matches());
        if (!quotable || !QUOTABLE_MEMBER_NAME.matcher(exception.getPropertyName()).matches()) {
            return UNKNOWN_MEMBER_DETAIL;
        }
        String member = memberPath(exception).orElse(exception.getPropertyName());
        return "Field '" + member + "' isn't recognized.";
    }

    /** {@code seats[2].label}, from Jackson's path; empty for the body itself. */
    private static Optional<String> memberPath(JacksonException exception) {
        StringBuilder path = new StringBuilder();
        for (JacksonException.Reference reference : exception.getPath()) {
            if (reference.getPropertyName() != null) {
                if (!path.isEmpty()) {
                    path.append('.');
                }
                path.append(reference.getPropertyName());
            } else if (reference.getIndex() >= 0) {
                path.append('[').append(reference.getIndex()).append(']');
            }
        }
        return path.isEmpty() ? Optional.empty() : Optional.of(path.toString());
    }

    /** What a JSON member must be: arrays and objects by their JSON shape, never their Java class. */
    private static String describeMember(Class<?> requiredType) {
        if (requiredType == null) {
            return "a valid value";
        }
        if (requiredType.isArray() || Collection.class.isAssignableFrom(requiredType)) {
            return "an array";
        }
        Class<?> type = ClassUtils.resolvePrimitiveIfNecessary(requiredType);
        boolean scalar = requiredType.isEnum() || type == String.class || type == Boolean.class
                || Number.class.isAssignableFrom(type) || type == LocalDate.class || type == LocalTime.class
                || type == Instant.class || type == OffsetDateTime.class;
        return scalar ? describe(requiredType) : "an object";
    }

    /** A client-friendly description of the type a parameter must have. */
    private static String describe(Class<?> requiredType) {
        if (requiredType == null) {
            return "a valid value";
        }
        if (requiredType == String.class) {
            return "a string";
        }
        if (requiredType.isEnum()) {
            return "one of " + Arrays.stream(requiredType.getEnumConstants())
                    .map(Object::toString)
                    .collect(Collectors.joining(", "));
        }
        Class<?> type = ClassUtils.resolvePrimitiveIfNecessary(requiredType);
        if (type == Integer.class || type == Long.class || type == Short.class || type == Byte.class) {
            return "an integer";
        }
        if (Number.class.isAssignableFrom(type)) {
            return "a number";
        }
        if (type == Boolean.class) {
            return "true or false";
        }
        if (type == LocalDate.class) {
            return "a date (yyyy-MM-dd)";
        }
        if (type == LocalTime.class) {
            return "a time (HH:mm)";
        }
        if (type == Instant.class || type == OffsetDateTime.class) {
            return "an ISO-8601 timestamp";
        }
        return "a valid " + requiredType.getSimpleName();
    }
}

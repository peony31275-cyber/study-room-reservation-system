package com.studyroom.common.error;

import java.net.URI;
import java.time.Clock;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.Objects;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ProblemDetail;

/**
 * Builds this API's RFC 9457 problem responses, so every error has the same members whatever
 * raises it:
 *
 * <ul>
 *   <li>{@code type}: {@code about:blank}</li>
 *   <li>{@code title}: the HTTP status's reason phrase</li>
 *   <li>{@code status}, {@code detail}</li>
 *   <li>{@code instance}: the request path, without the query string</li>
 *   <li>extensions: {@code code} (an {@link ErrorCode}) and {@code timestamp} (UTC, ISO-8601,
 *       millisecond precision, from the injected {@link Clock})</li>
 * </ul>
 *
 * <p>The global exception handler uses it for errors raised while handling requests. The security
 * handlers for 401 and 403 responses will use it too (Phase 1, Step 6).
 */
public final class ProblemDetailFactory {

    /** Extension member: the stable error code. */
    public static final String CODE = "code";
    /** Extension member: when the error happened. */
    public static final String TIMESTAMP = "timestamp";
    /** Extension member of {@link ErrorCode#VALIDATION_FAILED} problems: the invalid fields. */
    public static final String FIELD_ERRORS = "fieldErrors";

    /** RFC 9457's default problem type: the problem is described by its status and code alone. */
    private static final URI ABOUT_BLANK = URI.create("about:blank");

    private final Clock clock;

    public ProblemDetailFactory(Clock clock) {
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    /** A problem with the code's own HTTP status. */
    public ProblemDetail create(ErrorCode code, String detail, String requestPath) {
        return create(code, code.status(), detail, requestPath);
    }

    /** A problem with an explicit status, for errors whose status the framework decided. */
    public ProblemDetail create(ErrorCode code, HttpStatusCode status, String detail, String requestPath) {
        return complete(ProblemDetail.forStatusAndDetail(status, detail), code, requestPath);
    }

    /**
     * Adds this API's members to a problem someone else (such as Spring MVC) created. An error code
     * already present is kept; otherwise {@code code} is used.
     */
    public ProblemDetail complete(ProblemDetail problem, ErrorCode code, String requestPath) {
        // Spring Framework 7 leaves type unset (RFC 9457 reads a missing type as about:blank), and
        // the JSON would then omit it. This API always sends it explicitly.
        if (problem.getType() == null) {
            problem.setType(ABOUT_BLANK);
        }
        if (problem.getInstance() == null && requestPath != null) {
            try {
                problem.setInstance(URI.create(requestPath));
            } catch (IllegalArgumentException unusablePath) {
                // Leave instance unset rather than fail while reporting an error.
            }
        }
        Map<String, Object> properties = problem.getProperties();
        if (properties == null || !properties.containsKey(CODE)) {
            problem.setProperty(CODE, code.name());
        }
        problem.setProperty(TIMESTAMP, clock.instant().truncatedTo(ChronoUnit.MILLIS).toString());
        return problem;
    }
}

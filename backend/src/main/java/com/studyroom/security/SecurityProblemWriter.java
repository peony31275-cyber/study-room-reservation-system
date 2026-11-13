package com.studyroom.security;

import com.studyroom.common.error.ErrorCode;
import com.studyroom.common.error.ProblemDetailFactory;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.time.Clock;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.converter.json.JacksonJsonHttpMessageConverter;
import org.springframework.http.server.ServletServerHttpResponse;
import tools.jackson.databind.json.JsonMapper;

/**
 * Writes problem responses from inside the security filter chain. Requests rejected there never
 * reach Spring MVC, so {@code GlobalExceptionHandler} can't answer them. The responses are the same
 * as the handler's: same members, same JSON, {@code application/problem+json}.
 */
final class SecurityProblemWriter {

    private final ProblemDetailFactory problems;
    private final JacksonJsonHttpMessageConverter json;

    SecurityProblemWriter(Clock clock, JsonMapper jsonMapper) {
        this.problems = new ProblemDetailFactory(clock);
        // Built from Spring Boot's JsonMapper, so the JSON settings match Spring MVC's. This
        // builder-based constructor also registers Spring's ProblemDetail mixin, which writes the
        // extension members (code, timestamp) at the top level, as RFC 9457 requires.
        this.json = new JacksonJsonHttpMessageConverter(jsonMapper.rebuild());
    }

    /**
     * Writes a problem with the status of {@code code}, and an authentication challenge.
     *
     * @param wwwAuthenticate the RFC 6750 challenge for the {@code WWW-Authenticate} header
     */
    void write(HttpServletRequest request, HttpServletResponse response, ErrorCode code, String detail,
            String wwwAuthenticate) throws IOException {
        writeProblem(request, response, code, detail, wwwAuthenticate, null);
    }

    /** Writes a problem with the status of {@code code}, without a challenge: for server errors. */
    void write(HttpServletRequest request, HttpServletResponse response, ErrorCode code, String detail)
            throws IOException {
        writeProblem(request, response, code, detail, null, null);
    }

    /**
     * Writes a problem with the status of {@code code} and a {@code Retry-After} header, without a
     * challenge: for a server too busy to check the token now, which the client may ask again later.
     */
    void writeRetryLater(HttpServletRequest request, HttpServletResponse response, ErrorCode code, String detail,
            long retryAfterSeconds) throws IOException {
        writeProblem(request, response, code, detail, null, retryAfterSeconds);
    }

    private void writeProblem(HttpServletRequest request, HttpServletResponse response, ErrorCode code, String detail,
            String wwwAuthenticate, Long retryAfterSeconds) throws IOException {
        ProblemDetail problem = problems.create(code, detail, request.getRequestURI());
        ServletServerHttpResponse output = new ServletServerHttpResponse(response);
        output.setStatusCode(code.status());
        if (wwwAuthenticate != null) {
            output.getHeaders().set(HttpHeaders.WWW_AUTHENTICATE, wwwAuthenticate);
        }
        if (retryAfterSeconds != null) {
            output.getHeaders().set(HttpHeaders.RETRY_AFTER, Long.toString(retryAfterSeconds));
        }
        json.write(problem, MediaType.APPLICATION_PROBLEM_JSON, output);
        output.flush();
    }
}

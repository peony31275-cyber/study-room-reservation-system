package com.studyroom.security;

import com.studyroom.common.error.ErrorCode;
import com.studyroom.common.error.GlobalExceptionHandler;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.authentication.AuthenticationServiceException;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.security.web.authentication.AuthenticationFailureHandler;

/**
 * Answers requests whose bearer token couldn't be authenticated. Spring Security's
 * {@code BearerTokenAuthenticationFilter} calls it.
 *
 * <ul>
 *   <li><strong>The token or its account was rejected:</strong> the entry point answers, with 401
 *       {@code INVALID_ACCESS_TOKEN} (see {@link ProblemAuthenticationEntryPoint}).</li>
 *   <li><strong>Authentication couldn't be completed because something failed on the server</strong>
 *       ({@link AuthenticationServiceException}), typically the account lookup while the database
 *       is down: 500 {@code INTERNAL_SERVER_ERROR}, the same problem {@code GlobalExceptionHandler}
 *       returns for any unexpected error. The request is denied. It's not a 401, which would tell
 *       the client its token is bad.</li>
 * </ul>
 *
 * <p>Spring Security's default handler rethrows such failures out of the filter chain instead.
 * Only Spring Boot's fallback error page would then answer, without this API's problem format.
 */
final class ProblemAuthenticationFailureHandler implements AuthenticationFailureHandler {

    private static final Logger log = LoggerFactory.getLogger(ProblemAuthenticationFailureHandler.class);

    private final AuthenticationEntryPoint entryPoint;
    private final SecurityProblemWriter problems;

    ProblemAuthenticationFailureHandler(AuthenticationEntryPoint entryPoint, SecurityProblemWriter problems) {
        this.entryPoint = entryPoint;
        this.problems = problems;
    }

    @Override
    public void onAuthenticationFailure(HttpServletRequest request, HttpServletResponse response,
            AuthenticationException exception) throws IOException, ServletException {
        if (exception instanceof AuthenticationServiceException) {
            log.error("Couldn't authenticate the access token of {} {}", request.getMethod(), request.getRequestURI(), exception);
            problems.write(request, response, ErrorCode.INTERNAL_SERVER_ERROR, GlobalExceptionHandler.UNEXPECTED_DETAIL);
            return;
        }
        entryPoint.commence(request, response, exception);
    }
}

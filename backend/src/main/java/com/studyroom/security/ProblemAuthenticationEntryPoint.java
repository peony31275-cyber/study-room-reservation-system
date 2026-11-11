package com.studyroom.security;

import com.studyroom.common.error.ErrorCode;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;
import org.springframework.security.oauth2.server.resource.BearerTokenErrorCodes;
import org.springframework.security.web.AuthenticationEntryPoint;

/**
 * Answers requests that aren't authenticated. The {@code WWW-Authenticate} header carries the
 * RFC 6750 challenge, and the body is this API's problem document.
 *
 * <ul>
 *   <li>No access token, or credentials that aren't a Bearer token: 401
 *       {@code AUTHENTICATION_REQUIRED}, challenge {@code Bearer}.</li>
 *   <li>A malformed, expired, forged or otherwise invalid token, or a valid one whose account has
 *       since been deleted or disabled: 401 {@code INVALID_ACCESS_TOKEN}, challenge
 *       {@code Bearer error="invalid_token"}.</li>
 *   <li>An ambiguous request, such as one carrying two tokens: 400 {@code INVALID_REQUEST},
 *       challenge {@code Bearer error="invalid_request"}.</li>
 * </ul>
 *
 * <p>The response never says why a token was rejected. The reason is logged at debug level.
 */
final class ProblemAuthenticationEntryPoint implements AuthenticationEntryPoint {

    static final String AUTHENTICATION_REQUIRED_DETAIL =
            "This request needs an access token. Log in, then send the token as 'Authorization: Bearer <token>'.";
    static final String INVALID_TOKEN_DETAIL =
            "The access token is invalid or has expired, or its account is no longer active. Log in again to get a new one.";
    static final String INVALID_REQUEST_DETAIL =
            "The request's access token is ambiguous. Send exactly one token, in the Authorization header.";

    private static final Logger log = LoggerFactory.getLogger(ProblemAuthenticationEntryPoint.class);

    private final SecurityProblemWriter problems;

    ProblemAuthenticationEntryPoint(SecurityProblemWriter problems) {
        this.problems = problems;
    }

    @Override
    public void commence(HttpServletRequest request, HttpServletResponse response, AuthenticationException exception)
            throws IOException {
        if (exception instanceof OAuth2AuthenticationException tokenFailure) {
            log.debug("Rejected the access token of {} {}: {}",
                    request.getMethod(), request.getRequestURI(), tokenFailure.getError().getDescription());
            if (BearerTokenErrorCodes.INVALID_REQUEST.equals(tokenFailure.getError().getErrorCode())) {
                problems.write(request, response, ErrorCode.INVALID_REQUEST, INVALID_REQUEST_DETAIL,
                        "Bearer error=\"invalid_request\"");
            } else {
                problems.write(request, response, ErrorCode.INVALID_ACCESS_TOKEN, INVALID_TOKEN_DETAIL,
                        "Bearer error=\"invalid_token\"");
            }
            return;
        }
        log.debug("{} {} requires authentication ({})",
                request.getMethod(), request.getRequestURI(), exception.getClass().getSimpleName());
        problems.write(request, response, ErrorCode.AUTHENTICATION_REQUIRED, AUTHENTICATION_REQUIRED_DETAIL, "Bearer");
    }
}

package com.studyroom.security;

import com.studyroom.common.error.ErrorCode;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.access.AccessDeniedHandler;

/**
 * Answers authenticated requests that the account's role doesn't allow: 403
 * {@code ACCESS_DENIED}, with the RFC 6750 challenge {@code Bearer error="insufficient_scope"}. This
 * covers URL rules and method security ({@code @PreAuthorize}) alike.
 */
final class ProblemAccessDeniedHandler implements AccessDeniedHandler {

    static final String DETAIL = "Your account's role doesn't allow this request.";

    private static final Logger log = LoggerFactory.getLogger(ProblemAccessDeniedHandler.class);

    private final SecurityProblemWriter problems;

    ProblemAccessDeniedHandler(SecurityProblemWriter problems) {
        this.problems = problems;
    }

    @Override
    public void handle(HttpServletRequest request, HttpServletResponse response, AccessDeniedException exception)
            throws IOException {
        // Kept at info level: an account attempting something its role forbids is worth an audit trail.
        log.info("Access denied: {} {} for {}", request.getMethod(), request.getRequestURI(),
                CurrentUser.from(SecurityContextHolder.getContextHolderStrategy().getContext().getAuthentication())
                        .map(user -> "user " + user.id() + " (" + user.role() + ")")
                        .orElse("an unidentified caller"));
        problems.write(request, response, ErrorCode.ACCESS_DENIED, DETAIL, "Bearer error=\"insufficient_scope\"");
    }
}

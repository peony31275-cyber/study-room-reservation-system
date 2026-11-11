package com.studyroom.security;

import org.springframework.core.MethodParameter;
import org.springframework.security.authentication.AuthenticationCredentialsNotFoundException;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.support.WebDataBinderFactory;
import org.springframework.web.context.request.NativeWebRequest;
import org.springframework.web.method.support.HandlerMethodArgumentResolver;
import org.springframework.web.method.support.ModelAndViewContainer;

/**
 * Supplies {@link CurrentUser} parameters of controller methods.
 *
 * <p>On a protected endpoint the request is always authenticated by the time a controller runs. If
 * a {@code CurrentUser} is ever requested on a public endpoint without a token, this throws an
 * {@code AuthenticationException}, which Spring Security turns into a 401.
 */
final class CurrentUserArgumentResolver implements HandlerMethodArgumentResolver {

    @Override
    public boolean supportsParameter(MethodParameter parameter) {
        return CurrentUser.class.equals(parameter.getParameterType());
    }

    @Override
    public CurrentUser resolveArgument(MethodParameter parameter, ModelAndViewContainer mavContainer,
            NativeWebRequest webRequest, WebDataBinderFactory binderFactory) {
        return CurrentUser.from(SecurityContextHolder.getContextHolderStrategy().getContext().getAuthentication())
                .orElseThrow(() -> new AuthenticationCredentialsNotFoundException(
                        "The request isn't authenticated with an access token"));
    }
}

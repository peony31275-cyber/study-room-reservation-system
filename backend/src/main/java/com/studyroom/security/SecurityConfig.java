package com.studyroom.security;

import jakarta.servlet.DispatcherType;
import java.time.Clock;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationConverter;
import org.springframework.security.oauth2.server.resource.authentication.JwtGrantedAuthoritiesConverter;
import org.springframework.security.oauth2.server.resource.web.BearerTokenResolver;
import org.springframework.security.oauth2.server.resource.web.DefaultBearerTokenResolver;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.security.web.util.matcher.RequestMatcher;
import tools.jackson.databind.json.JsonMapper;

/**
 * HTTP security: a stateless API authenticated by Bearer JWT access tokens (Spring Security's
 * OAuth2 resource server), with explicit authorization rules.
 *
 * <ul>
 *   <li><strong>Public:</strong> {@code POST /api/v1/auth/login}, {@code GET /actuator/health} and
 *       its probes, and the API docs only where a profile enables them (the dev profile does).</li>
 *   <li><strong>{@code ADMIN} only:</strong> {@code /api/v1/admin/**}, and any other actuator
 *       endpoint, should one ever be exposed.</li>
 *   <li><strong>Everything else needs a valid token.</strong> Unknown paths are no exception, so a
 *       new endpoint is protected until a rule says otherwise. Method security
 *       ({@code @PreAuthorize}) adds finer rules on top.</li>
 * </ul>
 *
 * <p>Rejections are written as RFC 9457 problems, like every other API error.
 */
@Configuration(proxyBeanMethods = false)
@EnableWebSecurity
@EnableMethodSecurity
public class SecurityConfig {

    static final String LOGIN_PATH = "/api/v1/auth/login";

    @Bean
    SecurityFilterChain apiSecurityFilterChain(HttpSecurity http, Clock clock, JsonMapper jsonMapper,
            @Value("${springdoc.api-docs.enabled:false}") boolean apiDocsEnabled,
            @Value("${springdoc.swagger-ui.enabled:false}") boolean swaggerUiEnabled) throws Exception {
        SecurityProblemWriter problems = new SecurityProblemWriter(clock, jsonMapper);
        ProblemAuthenticationEntryPoint authenticationEntryPoint = new ProblemAuthenticationEntryPoint(problems);
        ProblemAccessDeniedHandler accessDeniedHandler = new ProblemAccessDeniedHandler(problems);

        http
                // CSRF protection defends credentials that browsers attach automatically: session
                // cookies and HTTP Basic. This API has neither. Its only credential is a token the
                // client sets explicitly in the Authorization header, which a cross-site request
                // can't add. Re-enable CSRF if a cookie ever carries credentials.
                .csrf(csrf -> csrf.disable())
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .requestCache(cache -> cache.disable())
                .httpBasic(basic -> basic.disable())
                .formLogin(form -> form.disable())
                .logout(logout -> logout.disable())
                .authorizeHttpRequests(requests -> {
                    // Spring Boot's fallback error page renders errors of other requests. It must keep
                    // their real status instead of answering 401 itself.
                    requests.dispatcherTypeMatchers(DispatcherType.ERROR).permitAll();
                    requests.requestMatchers(HttpMethod.POST, LOGIN_PATH).permitAll();
                    requests.requestMatchers(HttpMethod.GET, "/actuator/health", "/actuator/health/**").permitAll();
                    if (apiDocsEnabled) {
                        requests.requestMatchers(HttpMethod.GET, "/v3/api-docs", "/v3/api-docs/**").permitAll();
                    }
                    if (swaggerUiEnabled) {
                        requests.requestMatchers(HttpMethod.GET, "/swagger-ui.html", "/swagger-ui/**").permitAll();
                    }
                    requests.requestMatchers("/actuator", "/actuator/**").hasRole("ADMIN");
                    requests.requestMatchers("/api/v1/admin/**").hasRole("ADMIN");
                    requests.anyRequest().authenticated();
                })
                .oauth2ResourceServer(resourceServer -> resourceServer
                        .bearerTokenResolver(bearerTokenResolver())
                        .jwt(jwt -> jwt.jwtAuthenticationConverter(jwtAuthenticationConverter()))
                        .authenticationEntryPoint(authenticationEntryPoint)
                        .accessDeniedHandler(accessDeniedHandler))
                .exceptionHandling(exceptions -> exceptions
                        .authenticationEntryPoint(authenticationEntryPoint)
                        .accessDeniedHandler(accessDeniedHandler));
        return http.build();
    }

    /** BCrypt with Spring Security's default cost (10). It also verifies passwords at login. */
    @Bean
    PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }

    /**
     * Reads tokens from the {@code Authorization: Bearer} header only, never from query parameters
     * (which end up in logs and browser history) or form bodies. On the login endpoint it reads none
     * at all: a stale token a client still sends must not make the login itself fail.
     */
    static BearerTokenResolver bearerTokenResolver() {
        DefaultBearerTokenResolver headerOnly = new DefaultBearerTokenResolver();
        headerOnly.setAllowUriQueryParameter(false);
        headerOnly.setAllowFormEncodedBodyParameter(false);
        RequestMatcher login = PathPatternRequestMatcher.pathPattern(HttpMethod.POST, LOGIN_PATH);
        return request -> login.matches(request) ? null : headerOnly.resolve(request);
    }

    /** Maps the {@code role} claim to one authority: {@code STUDENT} becomes {@code ROLE_STUDENT}. */
    static JwtAuthenticationConverter jwtAuthenticationConverter() {
        JwtGrantedAuthoritiesConverter authorities = new JwtGrantedAuthoritiesConverter();
        authorities.setAuthoritiesClaimName(AccessTokenClaims.ROLE);
        authorities.setAuthorityPrefix(AccessTokenClaims.ROLE_AUTHORITY_PREFIX);

        JwtAuthenticationConverter converter = new JwtAuthenticationConverter();
        converter.setJwtGrantedAuthoritiesConverter(authorities);
        return converter;
    }
}

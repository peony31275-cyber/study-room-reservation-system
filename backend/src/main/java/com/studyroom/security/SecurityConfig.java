package com.studyroom.security;

import com.studyroom.user.UserService;
import jakarta.servlet.DispatcherType;
import java.time.Clock;
import java.util.List;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.convert.converter.Converter;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.ObjectPostProcessor;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.core.OAuth2AuthenticatedPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationConverter;
import org.springframework.security.oauth2.server.resource.web.BearerTokenResolver;
import org.springframework.security.oauth2.server.resource.web.DefaultBearerTokenResolver;
import org.springframework.security.oauth2.server.resource.web.authentication.BearerTokenAuthenticationFilter;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.AuthenticationFailureHandler;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.security.web.util.matcher.OrRequestMatcher;
import org.springframework.security.web.util.matcher.RequestMatcher;
import tools.jackson.databind.json.JsonMapper;

/**
 * HTTP security: a stateless API authenticated by Bearer JWT access tokens (Spring Security's
 * OAuth2 resource server), with explicit authorization rules.
 *
 * <ul>
 *   <li><strong>Public:</strong> {@code POST /api/v1/auth/login} and {@code POST
 *       /api/v1/auth/register}, {@code GET /actuator/health} and its probes, and the API docs only
 *       where a profile enables them (the dev profile does).</li>
 *   <li><strong>{@code ADMIN} only:</strong> {@code /api/v1/admin/**}, and any other actuator
 *       endpoint, should one ever be exposed.</li>
 *   <li><strong>Everything else needs a valid token.</strong> Unknown paths are no exception, so a
 *       new endpoint is protected until a rule says otherwise. Method security
 *       ({@code @PreAuthorize}) adds finer rules on top.</li>
 * </ul>
 *
 * <p><strong>The token proves identity; the database decides access.</strong> For every request
 * with a valid token, {@link AccountPrincipalConverter} reads the account's current role and
 * enabled flag from PostgreSQL, and the authorities come from that role. A disabled or deleted
 * account's token stops working at once, and a role change applies to the very next request. If
 * the account can't be read, the request is denied.
 *
 * <p>Rejections are written as RFC 9457 problems, like every other API error.
 */
@Configuration(proxyBeanMethods = false)
@EnableWebSecurity
@EnableMethodSecurity
public class SecurityConfig {

    static final String LOGIN_PATH = "/api/v1/auth/login";
    static final String REGISTER_PATH = "/api/v1/auth/register";

    @Bean
    SecurityFilterChain apiSecurityFilterChain(HttpSecurity http, Clock clock, JsonMapper jsonMapper, UserService users,
            @Value("${springdoc.api-docs.enabled:false}") boolean apiDocsEnabled,
            @Value("${springdoc.swagger-ui.enabled:false}") boolean swaggerUiEnabled) throws Exception {
        SecurityProblemWriter problems = new SecurityProblemWriter(clock, jsonMapper);
        ProblemAuthenticationEntryPoint authenticationEntryPoint = new ProblemAuthenticationEntryPoint(problems);
        ProblemAccessDeniedHandler accessDeniedHandler = new ProblemAccessDeniedHandler(problems);
        ProblemAuthenticationFailureHandler authenticationFailureHandler =
                new ProblemAuthenticationFailureHandler(authenticationEntryPoint, problems);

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
                    // POST only: any other method on these paths still needs a token.
                    requests.requestMatchers(HttpMethod.POST, LOGIN_PATH, REGISTER_PATH).permitAll();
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
                        .jwt(jwt -> jwt.jwtAuthenticationConverter(
                                jwtAuthenticationConverter(new AccountPrincipalConverter(users))))
                        .authenticationEntryPoint(authenticationEntryPoint)
                        .accessDeniedHandler(accessDeniedHandler)
                        // Spring Security serves RFC 9728 metadata at /.well-known/oauth-protected-resource,
                        // publicly and before any rule above applies. By default it claims support for
                        // certificate-bound tokens (RFC 8705), which this API doesn't offer.
                        .protectedResourceMetadata(metadata -> metadata.protectedResourceMetadataCustomizer(
                                resource -> resource.tlsClientCertificateBoundAccessTokens(false)))
                        .withObjectPostProcessor(failureHandler(authenticationFailureHandler)))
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
     * (which end up in logs and browser history) or form bodies. On the login and registration
     * endpoints it reads none at all: a stale token a client still sends must not make the login
     * or the registration itself fail.
     */
    static BearerTokenResolver bearerTokenResolver() {
        DefaultBearerTokenResolver headerOnly = new DefaultBearerTokenResolver();
        headerOnly.setAllowUriQueryParameter(false);
        headerOnly.setAllowFormEncodedBodyParameter(false);
        RequestMatcher tokenless = new OrRequestMatcher(
                PathPatternRequestMatcher.pathPattern(HttpMethod.POST, LOGIN_PATH),
                PathPatternRequestMatcher.pathPattern(HttpMethod.POST, REGISTER_PATH));
        return request -> tokenless.matches(request) ? null : headerOnly.resolve(request);
    }

    /**
     * Builds the authentication of a validated token. The token's claims grant nothing by
     * themselves. The principal, and with it the role authority ({@code ROLE_STUDENT} or
     * {@code ROLE_ADMIN}), comes from {@code accounts}, which reads the database. Spring Security
     * adds its {@code FACTOR_BEARER} authority, which no rule here uses.
     */
    static JwtAuthenticationConverter jwtAuthenticationConverter(Converter<Jwt, OAuth2AuthenticatedPrincipal> accounts) {
        JwtAuthenticationConverter converter = new JwtAuthenticationConverter();
        // The default would grant authorities from scope claims. Ours have none, and a token's
        // role claim, possibly outdated, must never become an authority either.
        converter.setJwtGrantedAuthoritiesConverter(token -> List.of());
        converter.setJwtPrincipalConverter(accounts);
        return converter;
    }

    /**
     * Gives {@code BearerTokenAuthenticationFilter} this API's failure handler. The resource-server
     * DSL has no setting for it, but post-processes the filter it creates, so no custom filter is
     * needed. The type argument makes the processor apply to that filter only.
     */
    private static ObjectPostProcessor<BearerTokenAuthenticationFilter> failureHandler(AuthenticationFailureHandler handler) {
        return new ObjectPostProcessor<BearerTokenAuthenticationFilter>() {
            @Override
            public <O extends BearerTokenAuthenticationFilter> O postProcess(O filter) {
                filter.setAuthenticationFailureHandler(handler);
                return filter;
            }
        };
    }
}

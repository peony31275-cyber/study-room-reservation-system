package com.studyroom.security;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtClaimNames;
import org.springframework.security.oauth2.jwt.JwtClaimValidator;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtIssuerValidator;
import org.springframework.security.oauth2.jwt.JwtTimestampValidator;
import org.springframework.security.oauth2.jwt.JwtTypeValidator;
import org.springframework.security.oauth2.jwt.JwtValidators;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;

/**
 * Signing and verification of access tokens, with Spring Security's built-in JWT support: HS256
 * with the configured key.
 *
 * <p>The decoder accepts only HS256 signatures made with this key. Unsigned tokens
 * ({@code alg: none}), other algorithms, other keys and malformed tokens fail before any claim is
 * read. {@link #accessTokenValidator} then checks the claims.
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(JwtProperties.class)
public class JwtConfig {

    /** The {@code typ} header of every token this service issues (RFC 7519, section 5.1). */
    static final String TOKEN_TYPE = "JWT";

    @Bean
    JwtEncoder jwtEncoder(JwtProperties properties) {
        return NimbusJwtEncoder.withSecretKey(properties.signingKey())
                .algorithm(MacAlgorithm.HS256)
                .build();
    }

    @Bean
    JwtDecoder jwtDecoder(JwtProperties properties, Clock clock) {
        NimbusJwtDecoder decoder = NimbusJwtDecoder.withSecretKey(properties.signingKey())
                .macAlgorithm(MacAlgorithm.HS256)
                .build();
        decoder.setJwtValidator(accessTokenValidator(properties.issuer(), clock));
        return decoder;
    }

    /**
     * The claim checks: Spring Security's default validators, made stricter in these ways.
     *
     * <ul>
     *   <li>{@code typ} must be {@code JWT}. The default also accepts a token without a type.</li>
     *   <li>{@code exp} and {@code iat} are required; the defaults accept tokens without them. Both
     *       are checked against the application {@link Clock}, with no leeway, because this service
     *       only verifies tokens it issued itself. {@code iat} mustn't be in the future.</li>
     *   <li>{@code iss} must be this service's issuer, {@code sub} a user id, {@code jti} present,
     *       and {@code role} one of the roles.</li>
     * </ul>
     */
    static OAuth2TokenValidator<Jwt> accessTokenValidator(String issuer, Clock clock) {
        JwtTimestampValidator expiry = new JwtTimestampValidator(Duration.ZERO);
        expiry.setClock(clock);
        expiry.setAllowEmptyExpiryClaim(false);

        // Not Spring Security's JwtIssuedAtValidator: that one accepts only tokens issued within its
        // clock skew of now, a check made for DPoP proofs. It would reject an access token moments
        // after it was issued.
        JwtClaimValidator<Object> issuedAt = new JwtClaimValidator<>(JwtClaimNames.IAT,
                iat -> iat instanceof Instant instant && !instant.isAfter(clock.instant()));

        List<OAuth2TokenValidator<Jwt>> validators = List.of(
                new JwtTypeValidator(TOKEN_TYPE),
                expiry,
                issuedAt,
                new JwtIssuerValidator(issuer),
                new JwtClaimValidator<>(JwtClaimNames.SUB, AccessTokenClaims::isUserId),
                new JwtClaimValidator<>(JwtClaimNames.JTI, AccessTokenClaims::isPresent),
                new JwtClaimValidator<>(AccessTokenClaims.ROLE, AccessTokenClaims::isRole));
        return JwtValidators.createDefaultWithValidators(validators);
    }
}

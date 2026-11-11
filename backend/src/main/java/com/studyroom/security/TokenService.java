package com.studyroom.security;

import com.studyroom.user.Role;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Objects;
import java.util.UUID;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.stereotype.Service;

/**
 * Issues signed access tokens.
 *
 * <p>Every claim comes from the server: the user id and role from the caller (which reads them
 * from the database), the issuer and lifetime from {@link JwtProperties}, and the time from the
 * application {@link Clock}. Nothing a client sends ends up in a token.
 *
 * <p>A token identifies its account; it doesn't decide what the account may do. The
 * {@code role} claim records the role at issue time only. Each request is authorized with the
 * role the database holds then (see {@link SecurityConfig}).
 */
@Service
public class TokenService {

    private final JwtEncoder encoder;
    private final JwtProperties properties;
    private final Clock clock;

    public TokenService(JwtEncoder encoder, JwtProperties properties, Clock clock) {
        this.encoder = encoder;
        this.properties = properties;
        this.clock = clock;
    }

    /**
     * Issues a token for the given account.
     *
     * @param userId the account's id, which becomes {@code sub}
     * @param role   the account's role as stored, which becomes {@code role}
     */
    public AccessToken issue(long userId, Role role) {
        if (userId < 1) {
            throw new IllegalArgumentException("userId must be positive");
        }
        Objects.requireNonNull(role, "role must not be null");

        // JWT timestamps are whole seconds (RFC 7519 NumericDate), so the returned ones are too.
        Instant issuedAt = clock.instant().truncatedTo(ChronoUnit.SECONDS);
        Instant expiresAt = issuedAt.plus(properties.accessTokenLifetime()).truncatedTo(ChronoUnit.SECONDS);

        JwtClaimsSet claims = JwtClaimsSet.builder()
                .issuer(properties.issuer())
                .subject(Long.toString(userId))
                .issuedAt(issuedAt)
                .expiresAt(expiresAt)
                .id(UUID.randomUUID().toString())
                .claim(AccessTokenClaims.ROLE, role.name())
                .build();
        JwsHeader header = JwsHeader.with(MacAlgorithm.HS256).type(JwtConfig.TOKEN_TYPE).build();

        String value = encoder.encode(JwtEncoderParameters.from(header, claims)).getTokenValue();
        return new AccessToken(value, issuedAt, expiresAt);
    }
}

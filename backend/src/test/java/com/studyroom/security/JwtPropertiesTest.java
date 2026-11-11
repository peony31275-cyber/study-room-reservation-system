package com.studyroom.security;

import static org.assertj.core.api.Assertions.assertThat;

import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtEncoder;

/**
 * The JWT configuration is validated at startup. The application refuses to start when it's
 * missing or invalid, and the failure never quotes the secret.
 */
class JwtPropertiesTest {

    private static final String VALID_SECRET = randomKey(32);

    private final ApplicationContextRunner contexts = new ApplicationContextRunner()
            .withUserConfiguration(JwtConfig.class)
            .withBean(Clock.class, Clock::systemUTC)
            .withPropertyValues(
                    "studyroom.security.jwt.issuer=test-issuer",
                    "studyroom.security.jwt.access-token-lifetime=60m");

    @Test
    void aValidConfigurationStarts() {
        contexts.withPropertyValues("studyroom.security.jwt.secret=" + VALID_SECRET).run(context -> {
            assertThat(context).hasNotFailed().hasSingleBean(JwtEncoder.class).hasSingleBean(JwtDecoder.class);
            JwtProperties properties = context.getBean(JwtProperties.class);
            assertThat(properties.issuer()).isEqualTo("test-issuer");
            assertThat(properties.accessTokenLifetime()).isEqualTo(Duration.ofMinutes(60));
            assertThat(properties.signingKey().getAlgorithm()).isEqualTo("HmacSHA256");
            assertThat(properties.signingKey().getEncoded()).hasSize(32);
        });
    }

    @Test
    void aLongerKeyIsAccepted() {
        contexts.withPropertyValues("studyroom.security.jwt.secret=" + randomKey(64))
                .run(context -> assertThat(context).hasNotFailed());
    }

    @Test
    void aMissingSecretStopsTheStartup() {
        contexts.run(context -> {
            assertThat(context).hasFailed();
            assertThat(messages(context.getStartupFailure()))
                    .anySatisfy(message -> assertThat(message).contains("studyroom.security.jwt"));
        });
    }

    @ParameterizedTest
    @MethodSource("invalidSecrets")
    void anInvalidSecretStopsTheStartupWithoutRevealingIt(String secret) {
        contexts.withPropertyValues("studyroom.security.jwt.secret=" + secret).run(context -> {
            assertThat(context).hasFailed();
            List<String> messages = messages(context.getStartupFailure());
            assertThat(messages).anySatisfy(message -> assertThat(message).contains("at least 32 bytes (256 bits)"));
            assertThat(messages).allSatisfy(message -> assertThat(message).doesNotContain(secret));
        });
    }

    static Stream<String> invalidSecrets() {
        return Stream.of(
                "this is not Base64!",
                randomKey(31),   // one byte short of 256 bits
                randomKey(16),
                "c2hvcnQ=");     // Base64 of "short"
    }

    @ParameterizedTest
    @ValueSource(strings = {"0s", "30s", "-5m", "25h"})
    void aLifetimeOutsideOneMinuteToOneDayStopsTheStartup(String lifetime) {
        contexts.withPropertyValues(
                        "studyroom.security.jwt.secret=" + VALID_SECRET,
                        "studyroom.security.jwt.access-token-lifetime=" + lifetime)
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(messages(context.getStartupFailure()))
                            .anySatisfy(message -> assertThat(message).contains("accessTokenLifetime"));
                });
    }

    @Test
    void aBlankIssuerStopsTheStartup() {
        contexts.withPropertyValues(
                        "studyroom.security.jwt.secret=" + VALID_SECRET,
                        "studyroom.security.jwt.issuer= ")
                .run(context -> assertThat(context).hasFailed());
    }

    @Test
    void toStringNeverShowsTheSecret() {
        JwtProperties properties = new JwtProperties("test-issuer", VALID_SECRET, Duration.ofMinutes(60));

        assertThat(properties.toString()).doesNotContain(VALID_SECRET).contains("secret=<redacted>");
    }

    private static List<String> messages(Throwable failure) {
        List<String> messages = new ArrayList<>();
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            messages.add(String.valueOf(cause.getMessage()));
        }
        return messages;
    }

    private static String randomKey(int bytes) {
        byte[] key = new byte[bytes];
        new SecureRandom().nextBytes(key);
        return Base64.getEncoder().encodeToString(key);
    }
}

package com.studyroom.demo;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.params.provider.Arguments.arguments;
import static org.mockito.Mockito.mock;

import java.time.Clock;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.transaction.PlatformTransactionManager;

/**
 * When the seeder exists: only with the {@code dev} profile and {@code app.demo.seed-enabled=true}
 * together. With both, a missing or rule-breaking demo password stops the startup. Checked with
 * Spring's own condition evaluation, in a small context with stand-in dependencies.
 */
class DemoDataSeederGateTest {

    private static final String PASSWORD = "Gate-Test-Passw0rd";

    private final ApplicationContextRunner contexts = new ApplicationContextRunner()
            .withUserConfiguration(DemoDataSeeder.class)
            .withBean(NamedParameterJdbcTemplate.class, () -> mock(NamedParameterJdbcTemplate.class))
            .withBean(PlatformTransactionManager.class, () -> mock(PlatformTransactionManager.class))
            .withBean(PasswordEncoder.class, () -> new BCryptPasswordEncoder(4))
            .withBean(Clock.class, Clock::systemUTC);

    @ParameterizedTest(name = "{0}")
    @MethodSource("configurationsWithoutSeeding")
    void thereIsNoSeederUnlessTheDevProfileAndTheSettingAreBothOn(String description, String[] properties) {
        contexts.withPropertyValues(properties)
                .withPropertyValues("app.demo.password=" + PASSWORD)
                .run(context -> assertThat(context).hasNotFailed().doesNotHaveBean(DemoDataSeeder.class));
    }

    static Stream<Arguments> configurationsWithoutSeeding() {
        return Stream.of(
                arguments("no profile, no setting", new String[0]),
                arguments("the setting without the dev profile", new String[] {"app.demo.seed-enabled=true"}),
                arguments("the setting in another profile",
                        new String[] {"spring.profiles.active=prod", "app.demo.seed-enabled=true"}),
                arguments("the dev profile without the setting", new String[] {"spring.profiles.active=dev"}),
                arguments("the dev profile with the setting off",
                        new String[] {"spring.profiles.active=dev", "app.demo.seed-enabled=false"}));
    }

    @Test
    void theDevProfileWithTheSettingOnHasTheSeeder() {
        contexts.withPropertyValues("spring.profiles.active=dev", "app.demo.seed-enabled=true", "app.demo.password=" + PASSWORD)
                .run(context -> assertThat(context).hasSingleBean(DemoDataSeeder.class));
    }

    @Test
    void seedingWithoutADemoPasswordStopsTheStartup() {
        contexts.withPropertyValues("spring.profiles.active=dev", "app.demo.seed-enabled=true")
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure()).rootCause()
                            .isInstanceOf(IllegalStateException.class)
                            .hasMessageContaining("no demo password is set")
                            .hasMessageContaining("STUDYROOM_DEMO_PASSWORD");
                });
    }

    @Test
    void aDemoPasswordThatBreaksThePasswordRulesStopsTheStartupWithoutQuotingIt() {
        String tooShort = "Tiny-7!";

        contexts.withPropertyValues("spring.profiles.active=dev", "app.demo.seed-enabled=true", "app.demo.password=" + tooShort)
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure()).rootCause()
                            .hasMessage("The demo password (STUDYROOM_DEMO_PASSWORD) must be at least 8 bytes long in UTF-8.")
                            .hasMessageNotContaining(tooShort);
                });
    }
}

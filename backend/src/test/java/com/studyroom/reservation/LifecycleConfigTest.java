package com.studyroom.reservation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.context.annotation.UserConfigurations;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.scheduling.config.FixedDelayTask;
import org.springframework.scheduling.config.ScheduledTaskHolder;

/**
 * The lifecycle job's schedule and settings, in a context of their own with the job mocked: the
 * schedule exists exactly when it's switched on, runs on a fixed delay at the application clock's
 * time, and a setting that makes no sense stops the application from starting. The job itself is
 * {@code ReservationLifecycleIT}.
 */
class LifecycleConfigTest {

    private static final Instant NOW = Instant.parse("2026-11-12T18:00:00.123456Z");

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(UserConfigurations.of(LifecycleConfig.class))
            .withBean(Clock.class, () -> Clock.fixed(NOW, ZoneOffset.UTC))
            .withPropertyValues("studyroom.lifecycle.interval=1m", "studyroom.lifecycle.batch-size=100");

    @Test
    void switchedOnTheJobRunsAtOnceAndThenOnAFixedDelayAtTheApplicationClocksTime() throws InterruptedException {
        ReservationLifecycle lifecycle = mock(ReservationLifecycle.class);
        CountDownLatch ran = new CountDownLatch(1);
        when(lifecycle.run(any())).thenAnswer(call -> {
            ran.countDown();
            return null;
        });

        runner.withBean(ReservationLifecycle.class, () -> lifecycle)
                .withPropertyValues("studyroom.lifecycle.enabled=true")
                .run(context -> {
                    assertThat(context).hasSingleBean(ReservationLifecycleScheduler.class);
                    assertThat(context.getBean(ScheduledTaskHolder.class).getScheduledTasks()).singleElement()
                            .satisfies(scheduled -> assertThat(scheduled.getTask()).isInstanceOfSatisfying(FixedDelayTask.class,
                                    task -> assertThat(task.getIntervalDuration()).isEqualTo(Duration.ofMinutes(1))));
                    assertThat(ran.await(10, TimeUnit.SECONDS)).as("the first run starts as the application does").isTrue();
                    verify(lifecycle, atLeastOnce()).run(NOW);
                });
    }

    @Test
    void onUnlessSwitchedOff() {
        runner.withBean(ReservationLifecycle.class, () -> mock(ReservationLifecycle.class))
                .run(context -> assertThat(context).hasSingleBean(ReservationLifecycleScheduler.class));
    }

    @Test
    void switchedOffNothingIsScheduledAtAll() {
        runner.withBean(ReservationLifecycle.class, () -> mock(ReservationLifecycle.class))
                .withPropertyValues("studyroom.lifecycle.enabled=false")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).doesNotHaveBean(ReservationLifecycleScheduler.class);
                    assertThat(context).doesNotHaveBean(ScheduledTaskHolder.class);
                    assertThat(context.getBean(LifecycleSettings.class).enabled()).isFalse();
                });
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '|', value = {
            "studyroom.lifecycle.interval=500ms|interval must be whole milliseconds, from 1s to 1h",
            "studyroom.lifecycle.interval=2h|interval must be whole milliseconds, from 1s to 1h",
            "studyroom.lifecycle.interval=PT1.0000005S|interval must be whole milliseconds, from 1s to 1h",
            "studyroom.lifecycle.interval=|interval",
            "studyroom.lifecycle.batch-size=0|batchSize",
            "studyroom.lifecycle.batch-size=1001|batchSize",
            "studyroom.lifecycle.enabled=sometimes|enabled"})
    void aSettingThatMakesNoSenseStopsTheApplicationFromStarting(String setting, String reason) {
        // The schedule off, unless the row says otherwise: the settings' own checks are under test.
        runner.withBean(ReservationLifecycle.class, () -> mock(ReservationLifecycle.class))
                .withPropertyValues("studyroom.lifecycle.enabled=false")
                .withPropertyValues(setting)
                .run(context -> assertThat(context).hasFailed().getFailure().satisfies(failure ->
                        assertThat(causes(failure)).contains(reason)));
    }

    @Test
    void theDefaultsInApplicationYmlAreTheDocumentedOnes() throws IOException {
        List<PropertySource<?>> applicationYml = new YamlPropertySourceLoader()
                .load("application.yml", new ClassPathResource("application.yml"));

        new ApplicationContextRunner()
                .withConfiguration(UserConfigurations.of(LifecycleConfig.class))
                .withBean(Clock.class, () -> Clock.fixed(NOW, ZoneOffset.UTC))
                .withBean(ReservationLifecycle.class, () -> mock(ReservationLifecycle.class))
                .withInitializer(context -> applicationYml.forEach(source -> context.getEnvironment().getPropertySources()
                        .addLast(source)))
                .run(context -> assertThat(context.getBean(LifecycleSettings.class))
                        .isEqualTo(new LifecycleSettings(true, Duration.ofMinutes(1), 100)));
    }

    private static String causes(Throwable failure) {
        StringBuilder messages = new StringBuilder();
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            messages.append(cause.getMessage()).append('\n');
        }
        return messages.toString();
    }
}

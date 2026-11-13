package com.studyroom.reservation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import com.studyroom.common.error.BusinessRuleViolationException;
import com.studyroom.common.error.ErrorCode;
import com.studyroom.common.error.TemporarilyUnavailableException;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.postgresql.util.PSQLException;
import org.postgresql.util.ServerErrorMessage;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * The retry of transient database failures, with a recording sleeper and a fixed random source, so
 * nothing actually waits: what's retried and what isn't, how often, how long between attempts, and
 * what's thrown when the attempts run out. {@code BookingConcurrencyIT} retries a real deadlock.
 */
class TransientFailureRetryTest {

    private static final BookingPolicy.Retry THREE_ATTEMPTS = new BookingPolicy.Retry(3, Duration.ofMillis(50),
            Duration.ofMillis(500));

    private final List<Duration> sleeps = new ArrayList<>();
    private final AtomicInteger attempts = new AtomicInteger();

    @AfterEach
    void leaveNoTransactionFlagBehind() {
        TransactionSynchronizationManager.setActualTransactionActive(false);
    }

    @Test
    void aSuccessIsReturnedAtOnce() {
        String result = retry(THREE_ATTEMPTS, 0.0).run(() -> {
            attempts.incrementAndGet();
            return "booked";
        });

        assertThat(result).isEqualTo("booked");
        assertThat(attempts).hasValue(1);
        assertThat(sleeps).isEmpty();
    }

    @ParameterizedTest(name = "SQLSTATE {0}")
    @ValueSource(strings = {"40P01", "40001"})
    void aDeadlockOrASerializationFailureIsRetriedAfterABackoff(String sqlState) {
        String result = retry(THREE_ATTEMPTS, 1.0).run(() -> {
            if (attempts.incrementAndGet() == 1) {
                throw failure(sqlState);
            }
            return "booked";
        });

        assertThat(result).isEqualTo("booked");
        assertThat(attempts).hasValue(2);
        assertThat(sleeps).containsExactly(Duration.ofMillis(50));
    }

    @Test
    void theAttemptsRunOutWithA503ThatCarriesTheLastFailure() {
        RuntimeException last = failure("40P01");

        TemporarilyUnavailableException exhausted = catchThrowableOfType(TemporarilyUnavailableException.class,
                () -> retry(THREE_ATTEMPTS, 1.0).run(() -> {
                    attempts.incrementAndGet();
                    throw last;
                }));

        assertThat(attempts).hasValue(3);
        assertThat(sleeps).as("between the attempts, doubling").containsExactly(Duration.ofMillis(50), Duration.ofMillis(100));
        assertThat(exhausted.getErrorCode()).isEqualTo(ErrorCode.TEMPORARILY_UNAVAILABLE);
        assertThat(exhausted.getDetail()).isEqualTo(TransientFailureRetry.EXHAUSTED_DETAIL);
        assertThat(exhausted.retryAfterSeconds()).isEqualTo(1);
        assertThat(exhausted).hasCause(last);
    }

    @Test
    void theBackoffDoublesUpToItsMaximumAndJitterShortensItByUpToHalf() {
        TransientFailureRetry longest = retry(THREE_ATTEMPTS, 1.0);
        TransientFailureRetry shortest = retry(THREE_ATTEMPTS, 0.0);

        assertThat(List.of(1, 2, 3, 4, 5, 6).stream().map(longest::backoff).toList()).containsExactly(Duration.ofMillis(50),
                Duration.ofMillis(100), Duration.ofMillis(200), Duration.ofMillis(400), Duration.ofMillis(500),
                Duration.ofMillis(500));
        assertThat(shortest.backoff(1)).isEqualTo(Duration.ofMillis(25));
        assertThat(shortest.backoff(6)).isEqualTo(Duration.ofMillis(250));
    }

    @Test
    void aConstraintViolationIsNeverRetried() {
        DataIntegrityViolationException seatTaken = new DataIntegrityViolationException("could not execute statement",
                driverError("23P01"));

        assertThatThrownBy(() -> retry(THREE_ATTEMPTS, 0.0).run(() -> {
            attempts.incrementAndGet();
            throw seatTaken;
        })).isSameAs(seatTaken);
        assertThat(attempts).hasValue(1);
        assertThat(sleeps).isEmpty();
    }

    @Test
    void aBrokenBusinessRuleIsNeverRetried() {
        BusinessRuleViolationException rule = new BusinessRuleViolationException(ErrorCode.START_TIME_IN_PAST, "past");

        assertThatThrownBy(() -> retry(THREE_ATTEMPTS, 0.0).run(() -> {
            attempts.incrementAndGet();
            throw rule;
        })).isSameAs(rule);
        assertThat(attempts).hasValue(1);
    }

    @Test
    void aLockFailureWithoutATransientSqlStateIsNotRetried() {
        // A lock timeout (55P03), or a lock failure that names no SQLSTATE at all, isn't a deadlock.
        PessimisticLockingFailureException timeout = new CannotAcquireLockException("lock timeout", driverError("55P03"));
        PessimisticLockingFailureException unknown = new CannotAcquireLockException("no driver error");

        for (RuntimeException failure : List.of(timeout, unknown)) {
            assertThatThrownBy(() -> retry(THREE_ATTEMPTS, 0.0).run(() -> {
                throw failure;
            })).isSameAs(failure);
        }
    }

    @Test
    void oneAttemptMeansNoRetry() {
        assertThatThrownBy(() -> retry(new BookingPolicy.Retry(1, Duration.ZERO, Duration.ZERO), 0.0).run(() -> {
            attempts.incrementAndGet();
            throw failure("40P01");
        })).isInstanceOf(TemporarilyUnavailableException.class);
        assertThat(attempts).hasValue(1);
        assertThat(sleeps).isEmpty();
    }

    @Test
    void itRefusesToRunInsideATransactionWhichARetryWouldReuseAfterItWasAborted() {
        TransactionSynchronizationManager.setActualTransactionActive(true);

        assertThatThrownBy(() -> retry(THREE_ATTEMPTS, 0.0).run(() -> "booked"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("Booking retries must run outside a transaction: each attempt needs a transaction of its own");
    }

    @Test
    void anInterruptedWaitGivesUpAndKeepsTheInterrupt() {
        TransientFailureRetry interrupted = new TransientFailureRetry("Booking", THREE_ATTEMPTS, duration -> {
            throw new InterruptedException("shutting down");
        }, () -> 0.0);

        try {
            assertThatThrownBy(() -> interrupted.run(() -> {
                throw failure("40P01");
            })).isInstanceOf(TemporarilyUnavailableException.class);
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void everyTransientFailureIsCountedWithItsSqlStateAndWhatHappenedNext() {
        SimpleMeterRegistry meters = new SimpleMeterRegistry();
        TransientFailureRetry counted = new TransientFailureRetry("Booking", THREE_ATTEMPTS, sleeps::add, () -> 0.0, meters);

        // Two deadlocks, then a success; then a booking whose three attempts all fail to serialize.
        counted.run(() -> {
            if (attempts.incrementAndGet() < 3) {
                throw failure("40P01");
            }
            return "booked";
        });
        assertThatThrownBy(() -> counted.run(() -> {
            throw failure("40001");
        })).isInstanceOf(TemporarilyUnavailableException.class);
        // A conflict isn't transient: it isn't counted.
        assertThatThrownBy(() -> counted.run(() -> {
            throw new DataIntegrityViolationException("exclusion", driverError("23P01"));
        })).isInstanceOf(DataIntegrityViolationException.class);

        assertThat(failures(meters, "40P01", "retried")).isEqualTo(2);
        assertThat(failures(meters, "40001", "retried")).isEqualTo(2);
        assertThat(failures(meters, "40001", "exhausted")).isEqualTo(1);
        assertThat(meters.find(TransientFailureRetry.FAILURES_METRIC).counters()).hasSize(3)
                .allSatisfy(counter -> assertThat(counter.getId().getTag("operation")).isEqualTo("Booking"));
    }

    // ---- Helpers ----

    private static double failures(SimpleMeterRegistry meters, String sqlState, String outcome) {
        Counter counter = meters.find(TransientFailureRetry.FAILURES_METRIC).tag("sqlstate", sqlState)
                .tag("outcome", outcome).counter();
        return counter == null ? 0 : counter.count();
    }

    private TransientFailureRetry retry(BookingPolicy.Retry settings, double random) {
        return new TransientFailureRetry("Booking", settings, sleeps::add, () -> random);
    }

    /** How Spring reports a statement PostgreSQL aborted with this SQLSTATE. */
    private static RuntimeException failure(String sqlState) {
        return new CannotAcquireLockException("could not execute statement", driverError(sqlState));
    }

    private static PSQLException driverError(String sqlState) {
        return new PSQLException(new ServerErrorMessage("SERROR\0C" + sqlState + "\0Msimulated\0"));
    }
}

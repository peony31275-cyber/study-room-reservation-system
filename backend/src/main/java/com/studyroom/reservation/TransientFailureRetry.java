package com.studyroom.reservation;

import com.studyroom.common.error.DatabaseErrorTranslator;
import com.studyroom.common.error.TemporarilyUnavailableException;
import java.time.Duration;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.DoubleSupplier;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Runs an operation again when PostgreSQL aborted its transaction for a transient reason, and gives
 * up with a 503 when that keeps happening.
 *
 * <ul>
 *   <li><strong>What's retried:</strong> exactly two SQLSTATEs, read from the driver's structured
 *       error wherever it sits in the cause chain: {@code 40P01} (the deadlock detector chose this
 *       transaction) and {@code 40001} (a serialization failure). In both, PostgreSQL rolled the whole
 *       transaction back, so running it again from the start is safe.</li>
 *   <li><strong>What isn't:</strong> everything else, on its first occurrence. A business rule, a
 *       missing seat, an exclusion violation ({@code 23P01}, a definite "the seat is taken") or a
 *       stale version would fail in exactly the same way again.</li>
 *   <li><strong>Each attempt is a fresh transaction.</strong> The operation must open its own, as a
 *       call to a {@code @Transactional} method of another bean does, so its rollback is complete
 *       before the next attempt begins. This class refuses to run inside a transaction: there, a
 *       retry would reuse the very transaction PostgreSQL has aborted.</li>
 *   <li><strong>Bounded, with backoff:</strong> at most {@code maxAttempts} attempts. The waits
 *       double from {@code initialBackoff} up to {@code maxBackoff}, each shortened by a random
 *       amount of up to half, so that requests that collided once don't collide again in step.</li>
 *   <li><strong>Exhausted:</strong> a {@link TemporarilyUnavailableException}, answered with 503 and
 *       {@code Retry-After}. Never a 409: the request wasn't decided, and nothing was saved.</li>
 * </ul>
 */
final class TransientFailureRetry {

    /** Deadlock detected, serialization failure. */
    static final Set<String> TRANSIENT_STATES = Set.of("40P01", "40001");

    static final String EXHAUSTED_DETAIL = "The request couldn't be completed because the database was busy with "
            + "conflicting requests, and nothing was saved. Try again in a moment.";

    private static final Logger log = LoggerFactory.getLogger(TransientFailureRetry.class);

    /** Waits between attempts; {@code Thread::sleep} outside tests. */
    @FunctionalInterface
    interface Sleeper {
        void sleep(Duration duration) throws InterruptedException;
    }

    private final String operation;
    private final BookingPolicy.Retry settings;
    private final Sleeper sleeper;
    private final DoubleSupplier random;

    /**
     * @param operation names the operation in log messages, such as "Booking"
     * @param random    uniform values in [0, 1), for the jitter
     */
    TransientFailureRetry(String operation, BookingPolicy.Retry settings, Sleeper sleeper, DoubleSupplier random) {
        this.operation = Objects.requireNonNull(operation, "operation must not be null");
        this.settings = Objects.requireNonNull(settings, "settings must not be null");
        this.sleeper = Objects.requireNonNull(sleeper, "sleeper must not be null");
        this.random = Objects.requireNonNull(random, "random must not be null");
    }

    /**
     * Runs {@code attempt} until it returns, fails for a reason that isn't transient, or has failed
     * transiently {@code maxAttempts} times.
     *
     * @throws IllegalStateException            if called inside a transaction
     * @throws TemporarilyUnavailableException  when every attempt failed transiently
     */
    <T> T run(Supplier<T> attempt) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException(operation + " retries must run outside a transaction: each attempt needs "
                    + "a transaction of its own");
        }
        for (int attemptNumber = 1; ; attemptNumber++) {
            try {
                return attempt.get();
            } catch (RuntimeException failure) {
                Optional<String> transientState = transientState(failure);
                if (transientState.isEmpty()) {
                    throw failure;
                }
                if (attemptNumber >= settings.maxAttempts()) {
                    log.warn("{} failed with SQLSTATE {} on attempt {} of {}; giving up", operation, transientState.get(),
                            attemptNumber, settings.maxAttempts());
                    throw new TemporarilyUnavailableException(EXHAUSTED_DETAIL, settings.maxBackoff(), failure);
                }
                Duration wait = backoff(attemptNumber);
                log.warn("{} failed with SQLSTATE {} on attempt {} of {}; retrying in a new transaction in {} ms",
                        operation, transientState.get(), attemptNumber, settings.maxAttempts(), wait.toMillis());
                pause(wait, failure);
            }
        }
    }

    /**
     * The wait after the given failed attempt: {@code initialBackoff × 2^(attempt − 1)}, at most
     * {@code maxBackoff}, then shortened by a random fraction of up to half.
     */
    Duration backoff(int failedAttempt) {
        Duration ceiling = settings.initialBackoff();
        for (int doubling = 1; doubling < failedAttempt && ceiling.compareTo(settings.maxBackoff()) < 0; doubling++) {
            ceiling = ceiling.multipliedBy(2);
        }
        if (ceiling.compareTo(settings.maxBackoff()) > 0) {
            ceiling = settings.maxBackoff();
        }
        double factor = 0.5 + 0.5 * random.getAsDouble();
        return Duration.ofNanos(Math.round(ceiling.toNanos() * factor));
    }

    /** The SQLSTATE of the failure if it's one worth retrying. */
    static Optional<String> transientState(Throwable failure) {
        return DatabaseErrorTranslator.sqlStateOf(failure).filter(TRANSIENT_STATES::contains);
    }

    private void pause(Duration wait, RuntimeException failure) {
        try {
            sleeper.sleep(wait);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new TemporarilyUnavailableException(EXHAUSTED_DETAIL, settings.maxBackoff(), failure);
        }
    }
}

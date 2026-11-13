package com.studyroom.cache;

import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Keeps a Redis outage from slowing every request down. After a failed Redis call, the cache leaves
 * Redis alone for {@code studyroom.cache.failure-backoff} and its callers answer from PostgreSQL;
 * then a single call tries Redis again, and its outcome decides: a success puts Redis back in use, a
 * failure starts another backoff. Without it, while Redis hangs, every request would wait out the
 * command timeout before falling back, and every booking would wait it out before its invalidation
 * gave up.
 *
 * <p><strong>Reported once per outage:</strong> the first failure is logged at WARN, with the
 * innermost cause's type and the first line of its message, cut to 200 characters (such as
 * "RedisCommandTimeoutException: Command timed out after 250 millisecond(s)"), without a stack
 * trace; later ones at DEBUG, and the recovery at INFO. Nothing the cache stores is sensitive (room
 * and seat details, which every signed-in user may see), and the Redis password never appears in a
 * client error. Every failure is counted, as {@value #ERRORS_METRIC} with the tag {@code operation}.
 *
 * <p>Thread-safe and lock-free; the races it allows are benign (a call that started just before a
 * failure still finishes, and records what it saw).
 */
public final class RedisCircuitBreaker {

    /** Failed Redis calls, by {@code operation}: {@code lookup}, {@code store}, {@code invalidation} (and {@code decode}, an unreadable entry). */
    public static final String ERRORS_METRIC = "studyroom.cache.errors";

    private static final Logger log = LoggerFactory.getLogger(RedisCircuitBreaker.class);

    /** A message is quoted up to this length, so an unusual one can't flood the log. */
    private static final int MESSAGE_LIMIT = 200;

    private final Duration backoff;
    private final LongSupplier nanoTime;
    private final MeterRegistry meters;

    /** Whether a recent failure keeps Redis out of use. */
    private volatile boolean open;
    /** While open: the {@link System#nanoTime} from which the next call may try Redis again. */
    private final AtomicLong nextAttempt = new AtomicLong();
    /** Whether the current outage has been reported, so it's logged once. */
    private final AtomicBoolean reported = new AtomicBoolean();

    public RedisCircuitBreaker(Duration backoff, MeterRegistry meters) {
        this(backoff, meters, System::nanoTime);
    }

    /** With a clock of its own, for tests: {@code nanoTime} reads like {@link System#nanoTime()}. */
    RedisCircuitBreaker(Duration backoff, MeterRegistry meters, LongSupplier nanoTime) {
        this.backoff = backoff;
        this.meters = meters;
        this.nanoTime = nanoTime;
    }

    /**
     * Whether to call Redis now: always while it works; after a failure, not until the backoff has
     * passed, and then for exactly one caller per backoff, until a call succeeds. A caller that's
     * allowed must report the call's outcome.
     */
    public boolean allowsCalls() {
        if (!open) {
            return true;
        }
        long now = nanoTime.getAsLong();
        long attempt = nextAttempt.get();
        return now - attempt >= 0 && nextAttempt.compareAndSet(attempt, now + backoff.toNanos());
    }

    /** Whether Redis is out of use after a failure. For logs and tests. */
    public boolean isOpen() {
        return open;
    }

    /** A Redis call succeeded: Redis is back in use, if it wasn't. */
    public void recordSuccess() {
        if (open) {
            open = false;
        }
        if (reported.get() && reported.compareAndSet(true, false)) {
            log.info("Redis is reachable again: the availability cache is back in use");
        }
    }

    /**
     * A Redis call failed: Redis is out of use for the backoff, and the failure is counted.
     *
     * @param operation what the call was for, one of a few fixed words: the metric's tag
     */
    public void recordFailure(String operation, RuntimeException failure) {
        nextAttempt.set(nanoTime.getAsLong() + backoff.toNanos());
        open = true;
        meters.counter(ERRORS_METRIC, "operation", operation).increment();
        if (reported.compareAndSet(false, true)) {
            log.warn("Redis is unavailable ({} failed: {}). The availability cache is bypassed and PostgreSQL answers "
                    + "alone; Redis is tried again every {} ms", operation, describe(failure), backoff.toMillis());
        } else {
            log.debug("Redis is still unavailable ({} failed: {})", operation, describe(failure));
        }
    }

    /** The innermost cause's type and message: what went wrong, without the layers around it. */
    static String describe(Throwable failure) {
        Throwable cause = failure;
        while (cause.getCause() != null && cause.getCause() != cause) {
            cause = cause.getCause();
        }
        String message = cause.getMessage();
        if (message == null || message.isBlank()) {
            return cause.getClass().getSimpleName();
        }
        String line = message.strip().lines().findFirst().orElse("");
        return cause.getClass().getSimpleName() + ": "
                + (line.length() > MESSAGE_LIMIT ? line.substring(0, MESSAGE_LIMIT) + "..." : line);
    }
}

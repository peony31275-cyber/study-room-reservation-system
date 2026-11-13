package com.studyroom.cache;

import static org.assertj.core.api.Assertions.assertThat;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.data.redis.RedisConnectionFailureException;

/**
 * The circuit breaker on a clock the test moves: no Redis call for a backoff after a failure, then
 * exactly one, whose outcome decides; one log line per outage and one per recovery; every failure
 * counted by operation.
 */
@ExtendWith(OutputCaptureExtension.class)
class RedisCircuitBreakerTest {

    private static final Duration BACKOFF = Duration.ofSeconds(1);

    /** Near the end of the range on purpose: System.nanoTime may be anywhere, and wraps around. */
    private final AtomicLong nanos = new AtomicLong(Long.MAX_VALUE - BACKOFF.toNanos() / 2);
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private final RedisCircuitBreaker breaker = new RedisCircuitBreaker(BACKOFF, meters, nanos::get);

    @Test
    void whileRedisWorksEveryCallIsAllowed() {
        assertThat(IntStream.range(0, 5).mapToObj(attempt -> breaker.allowsCalls())).containsOnly(true);
        breaker.recordSuccess();
        assertThat(breaker.allowsCalls()).isTrue();
        assertThat(breaker.isOpen()).isFalse();
    }

    @Test
    void afterAFailureNoCallUntilTheBackoffHasPassedThenExactlyOne() {
        breaker.recordFailure("lookup", timeout());

        assertThat(breaker.isOpen()).isTrue();
        assertThat(breaker.allowsCalls()).isFalse();
        advance(BACKOFF.minusNanos(1));
        assertThat(breaker.allowsCalls()).as("1 ns before the backoff has passed").isFalse();
        advance(Duration.ofNanos(1));
        assertThat(breaker.allowsCalls()).as("the one call that tries Redis again").isTrue();
        assertThat(breaker.allowsCalls()).as("everyone else, while that call is out").isFalse();
        assertThat(breaker.allowsCalls()).isFalse();
    }

    @Test
    void theRetrysOutcomeDecidesAFailureStartsAnotherBackoffASuccessEndsTheOutage() {
        breaker.recordFailure("lookup", timeout());
        advance(BACKOFF);
        assertThat(breaker.allowsCalls()).isTrue();
        breaker.recordFailure("lookup", timeout());

        advance(BACKOFF.minusNanos(1));
        assertThat(breaker.allowsCalls()).as("a new backoff from the second failure").isFalse();
        advance(Duration.ofNanos(1));
        assertThat(breaker.allowsCalls()).isTrue();
        breaker.recordSuccess();

        assertThat(breaker.isOpen()).isFalse();
        assertThat(IntStream.range(0, 5).mapToObj(attempt -> breaker.allowsCalls())).containsOnly(true);
    }

    @Test
    void aRetryThatNeverReportsBlocksOnlyUntilTheNextBackoff() {
        breaker.recordFailure("store", timeout());
        advance(BACKOFF);
        assertThat(breaker.allowsCalls()).isTrue();

        advance(BACKOFF);

        assertThat(breaker.allowsCalls()).as("another caller tries, a backoff later").isTrue();
    }

    @Test
    void eachOutageIsLoggedOnceAtWarnAndItsEndOnceAtInfo(CapturedOutput output) {
        breaker.recordFailure("lookup", timeout());
        breaker.recordFailure("store", timeout());
        breaker.recordFailure("invalidation", refused());
        breaker.recordSuccess();
        breaker.recordSuccess();

        assertThat(output.getOut().lines().filter(line -> line.contains(" WARN ")))
                .singleElement().asString()
                .contains("Redis is unavailable (lookup failed: RedisCommandTimeoutException: Command timed out after "
                        + "250 millisecond(s))")
                .contains("PostgreSQL answers alone").contains("tried again every 1000 ms");
        assertThat(output.getOut().lines().filter(line -> line.contains("Redis is reachable again"))).hasSize(1);

        breaker.recordFailure("lookup", refused());
        assertThat(output.getOut().lines().filter(line -> line.contains(" WARN "))).as("a second outage").hasSize(2);
    }

    @Test
    void everyFailureIsCountedByOperation() {
        breaker.recordFailure("lookup", timeout());
        breaker.recordFailure("lookup", refused());
        breaker.recordFailure("invalidation", refused());

        assertThat(meters.get(RedisCircuitBreaker.ERRORS_METRIC).tag("operation", "lookup").counter().count()).isEqualTo(2);
        assertThat(meters.get(RedisCircuitBreaker.ERRORS_METRIC).tag("operation", "invalidation").counter().count())
                .isEqualTo(1);
        assertThat(meters.find(RedisCircuitBreaker.ERRORS_METRIC).tag("operation", "store").counter()).isNull();
    }

    @Test
    void aFailureIsDescribedByItsInnermostCausesTypeAndFirstLineCutShort() {
        assertThat(RedisCircuitBreaker.describe(refused()))
                .isEqualTo("ConnectException: Connection refused: localhost/127.0.0.1:6379");
        assertThat(RedisCircuitBreaker.describe(new IllegalStateException())).isEqualTo("IllegalStateException");
        assertThat(RedisCircuitBreaker.describe(new IllegalStateException("first line\nsecond line")))
                .isEqualTo("IllegalStateException: first line");
        assertThat(RedisCircuitBreaker.describe(new IllegalStateException("x".repeat(500))))
                .hasSize("IllegalStateException: ".length() + 200 + "...".length()).endsWith("x...");
    }

    private void advance(Duration duration) {
        nanos.addAndGet(duration.toNanos());
    }

    private static RuntimeException timeout() {
        return new QueryTimeoutException("Redis command timed out",
                new io.lettuce.core.RedisCommandTimeoutException("Command timed out after 250 millisecond(s)"));
    }

    private static RuntimeException refused() {
        return new RedisConnectionFailureException("Unable to connect to Redis",
                new io.lettuce.core.RedisConnectionException("Unable to connect to localhost/<unresolved>:6379",
                        new java.net.ConnectException("Connection refused: localhost/127.0.0.1:6379")));
    }
}

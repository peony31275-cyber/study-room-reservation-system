package com.studyroom.availability;

import static com.studyroom.support.BookingFixture.MAIN;
import static com.studyroom.support.BookingFixture.SPARE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.studyroom.cache.RedisCircuitBreaker;
import com.studyroom.reservation.TestLifecycle;
import com.studyroom.security.TokenService;
import com.studyroom.support.ApiClient.Reply;
import com.studyroom.support.BookingApi;
import com.studyroom.support.BookingFixture;
import com.studyroom.support.BookingFixture.Catalog;
import com.studyroom.support.RedisContainerConfiguration;
import com.studyroom.support.TcpProxy;
import com.studyroom.support.TestClockConfiguration;
import com.studyroom.support.TestcontainersConfiguration;
import com.studyroom.user.TestUsers;
import com.studyroom.user.TestUsers.TestUser;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Import;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;

/**
 * Redis failing under a running application, with caching on: the application reaches Redis through
 * a {@link TcpProxy} the test cuts (Redis gone: connections closed, new ones refused), stalls (Redis
 * hanging: nothing answers) and restores. Throughout, every request is answered, from PostgreSQL:
 * availability with the right seats, never an answer cached before the outage; bookings,
 * cancellations and check-ins exactly as without a cache, PostgreSQL refusing a taken seat and nothing
 * else; the lifecycle job recording its changes. A hung Redis costs one request the command timeout,
 * then the circuit breaker leaves it alone. When Redis is back, the invalidations it missed are
 * applied before any cached answer is served again, and caching resumes.
 *
 * <p>A context of its own, closed after the class, with a shorter backoff ({@code 200ms}) so recovery
 * is quick. Recovery is waited for by polling the application, never by sleeping a guessed time.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "studyroom.cache.enabled=true",
        "studyroom.cache.failure-backoff=200ms"})
@Import({TestcontainersConfiguration.class, TestClockConfiguration.class, TestUsers.class, BookingFixture.class})
@ExtendWith(OutputCaptureExtension.class)
@DirtiesContext
@Timeout(value = 3, unit = TimeUnit.MINUTES)
class RedisOutageIT {

    private static final GenericContainer<?> REDIS = RedisContainerConfiguration.newRedisContainer();
    private static TcpProxy proxy;

    @LocalServerPort
    private int port;

    @Autowired
    private BookingFixture fixture;

    @Autowired
    private TestUsers testUsers;

    @Autowired
    private TokenService tokens;

    @Autowired
    private AvailabilityCache cache;

    @Autowired
    private RedisCircuitBreaker breaker;

    @Autowired
    private MeterRegistry meters;

    @Autowired
    private ApplicationContext context;

    private BookingApi api;
    private Catalog catalog;
    private TestUser student;
    private long main;
    private Instant ten;
    private Instant noon;

    @DynamicPropertySource
    static void redisBehindAProxy(DynamicPropertyRegistry registry) {
        REDIS.start();
        proxy = TcpProxy.start(REDIS.getHost(), REDIS.getMappedPort(RedisContainerConfiguration.REDIS_PORT));
        registry.add("spring.data.redis.host", () -> "127.0.0.1");
        registry.add("spring.data.redis.port", () -> proxy.port());
    }

    @AfterAll
    static void stopRedis() {
        if (proxy != null) {
            proxy.close();
        }
        REDIS.stop();
    }

    @BeforeEach
    void startFromTheCatalogWithRedisInUse() {
        proxy.restore();
        catalog = fixture.reset();
        api = new BookingApi(port, tokens, fixture);
        student = testUsers.student();
        main = catalog.room(MAIN);
        ten = fixture.at(1, "10:00");
        noon = fixture.at(1, "12:00");
        awaitRedisInUse();
    }

    @Test
    void withRedisGoneEveryRequestIsAnsweredAndBookingsWorkExactlyAsBefore(CapturedOutput output) {
        List<String> beforeTheOutage = free();
        assertThat(free()).as("cached").isEqualTo(beforeTheOutage);
        double fallbacks = lookups("fallback");
        double lookupErrors = errors("lookup");

        proxy.cut();

        assertThat(free()).as("from PostgreSQL, the same seats").isEqualTo(beforeTheOutage);
        TestUser booker = testUsers.student();
        long booked = api.booked(booker, seat("M1"), ten, noon);
        assertThat(free()).as("from PostgreSQL: never the answer cached before").doesNotContain("M1");
        api.book(testUsers.student(), seat("M1"), ten, noon).problem(409, "SEAT_ALREADY_RESERVED");
        api.book(testUsers.student(), seat("M2"), ten, noon).expect(201);
        api.cancel(booker, booked).expect(200);
        assertThat(free()).contains("M1").doesNotContain("M2");
        TestUser early = testUsers.student();
        long soon = api.booked(early, seat("M3"), fixture.at(0, "08:00"), fixture.at(0, "09:00"));
        fixture.clock().setInstant(fixture.at(0, "07:50"));
        api.checkIn(early, soon).expect(200);

        assertThat(lookups("fallback") - fallbacks).isGreaterThanOrEqualTo(3);
        assertThat(errors("lookup") - lookupErrors).isPositive();
        assertThat(cache.hasDeferredInvalidations()).as("the booking's and the cancellations'").isTrue();
        assertThat(output.getOut().lines().filter(line -> line.contains("Redis is unavailable"))).hasSize(1);
        assertThat(output.getAll()).as("no access token, whole or in part (a JWT starts with eyJ)")
                .doesNotContain("eyJ", "Bearer ");
    }

    @Test
    void whenRedisIsBackTheInvalidationsItMissedApplyBeforeAnyCachedAnswerIsServed(CapturedOutput output) throws Exception {
        assertThat(free()).contains("M1");
        String generation = REDIS.execInContainer("redis-cli", "GET", AvailabilityCache.generationKey(main)).getStdout()
                .strip();
        proxy.cut();

        api.booked(testUsers.student(), seat("M1"), ten, noon);
        assertThat(cache.hasDeferredInvalidations()).isTrue();
        assertThat(REDIS.execInContainer("redis-cli", "GET", AvailabilityCache.generationKey(main)).getStdout().strip())
                .as("Redis still holds the answer from before the booking, in the room's current generation")
                .isEqualTo(generation);
        double retried = invalidations("booking", "retried");
        proxy.restore();

        List<List<String>> seen = new ArrayList<>();
        await().atMost(20, TimeUnit.SECONDS).pollInterval(50, TimeUnit.MILLISECONDS).until(() -> {
            seen.add(free());
            return !breaker.isOpen();
        });
        double hits = lookups("hit");

        assertThat(seen).as("every answer, during the recovery too").allSatisfy(free -> assertThat(free).doesNotContain("M1"));
        assertThat(cache.hasDeferredInvalidations()).isFalse();
        assertThat(free()).doesNotContain("M1");
        assertThat(lookups("hit") - hits).as("caching resumed").isEqualTo(1);
        assertThat(invalidations("booking", "retried") - retried).isEqualTo(1);
        assertThat(output.getOut()).contains("Redis is reachable again").contains("deferred room invalidation(s) applied");
    }

    @Test
    void aHungRedisCostsOneRequestTheTimeoutAndIsThenLeftAloneForTheBackoff() {
        assertThat(free()).hasSize(8);
        proxy.stall();

        long started = System.nanoTime();
        assertThat(free()).as("from PostgreSQL, once the command has timed out").hasSize(8);
        Duration first = Duration.ofNanos(System.nanoTime() - started);
        assertThat(breaker.isOpen()).isTrue();
        assertThat(first).as("bounded by the 250ms command timeout, with room for a slow machine")
                .isLessThan(Duration.ofSeconds(5));

        Reply booking = api.book(testUsers.student(), seat("M1"), ten, noon);
        booking.expect(201);
        assertThat(free()).doesNotContain("M1");

        proxy.restore();
        awaitRedisInUse();
        assertThat(free()).doesNotContain("M1");
    }

    @Test
    void theLifecycleJobRecordsItsChangesWithRedisGoneAndTheirRoomsAreInvalidatedOnceItsBack() {
        // Since 07:00 (the clock reads 07:30), not checked in to: due as a no-show since 07:15.
        long late = fixture.insertReservation(testUsers.student().id(), seat("M1"), fixture.at(0, "07:00"),
                fixture.at(0, "10:00"), "CONFIRMED");
        Instant eight = fixture.at(0, "08:00");
        Instant nine = fixture.at(0, "09:00");
        assertThat(free(eight, nine)).as("cached: taken").doesNotContain("M1");
        double deferred = invalidations("no-show", "deferred");
        proxy.cut();

        TestLifecycle.runAt(context, fixture.clock().instant());

        assertThat(fixture.row(late).get("status")).isEqualTo("NO_SHOW");
        assertThat(invalidations("no-show", "deferred") - deferred).isEqualTo(1);
        assertThat(free(eight, nine)).contains("M1");
        proxy.restore();
        List<List<String>> seen = new ArrayList<>();
        await().atMost(20, TimeUnit.SECONDS).pollInterval(50, TimeUnit.MILLISECONDS).until(() -> {
            seen.add(free(eight, nine));
            return !breaker.isOpen() && !cache.hasDeferredInvalidations();
        });
        assertThat(seen).allSatisfy(free -> assertThat(free).contains("M1"));
    }

    // ---- Helpers ----

    /** Waits until a lookup has used Redis again and nothing is left to invalidate. */
    private void awaitRedisInUse() {
        long spare = catalog.room(SPARE);
        await().atMost(20, TimeUnit.SECONDS).pollInterval(50, TimeUnit.MILLISECONDS).until(() -> {
            api.availability(student, spare, ten, noon).expect(200);
            return !breaker.isOpen() && !cache.hasDeferredInvalidations();
        });
    }

    private List<String> free() {
        return free(ten, noon);
    }

    private List<String> free(Instant start, Instant end) {
        return api.availability(student, main, start, end).expect(200).read("$.availableSeats[*].label");
    }

    private long seat(String label) {
        return catalog.seat(MAIN, label);
    }

    private double count(String name, String... tags) {
        Counter counter = meters.find(name).tags(tags).counter();
        return counter == null ? 0 : counter.count();
    }

    private double lookups(String result) {
        return count(AvailabilityCache.LOOKUPS_METRIC, "result", result);
    }

    private double errors(String operation) {
        return count(RedisCircuitBreaker.ERRORS_METRIC, "operation", operation);
    }

    private double invalidations(String cause, String outcome) {
        return count(AvailabilityCache.INVALIDATIONS_METRIC, "cause", cause, "outcome", outcome);
    }
}

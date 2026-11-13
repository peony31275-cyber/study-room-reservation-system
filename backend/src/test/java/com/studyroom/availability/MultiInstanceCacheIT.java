package com.studyroom.availability;

import static com.studyroom.support.BookingFixture.MAIN;
import static org.assertj.core.api.Assertions.assertThat;

import com.studyroom.StudyRoomApplication;
import com.studyroom.reservation.TestLifecycle;
import com.studyroom.security.TokenService;
import com.studyroom.support.BookingApi;
import com.studyroom.support.BookingFixture;
import com.studyroom.support.BookingFixture.Catalog;
import com.studyroom.support.CachedBookingApiTest;
import com.studyroom.support.MutableClock;
import com.studyroom.support.RedisContainerConfiguration;
import com.studyroom.user.TestUsers;
import com.studyroom.user.TestUsers.TestUser;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.support.GenericApplicationContext;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Two application instances sharing one PostgreSQL and one Redis, as behind a load balancer: the
 * test context (instance A) and a second, complete application started here (instance B), on the same
 * containers and the same test clock. An answer one caches is a hit on the other; a booking, a
 * cancellation, an administrator's change or the lifecycle job on one invalidates the room for both,
 * before the change's response; and the late write is just as harmless when the booking that
 * outdates it comes from the other instance. The generations live in Redis, so no instance needs to
 * know the others exist.
 */
@CachedBookingApiTest
@Timeout(value = 3, unit = TimeUnit.MINUTES)
class MultiInstanceCacheIT {

    /** Instance B, started once for the class and closed after it. */
    private static ConfigurableApplicationContext second;

    @LocalServerPort
    private int port;

    @Autowired
    private BookingFixture fixture;

    @Autowired
    private TestUsers testUsers;

    @Autowired
    private TokenService tokens;

    @Autowired
    private MutableClock clock;

    @Autowired
    private PostgreSQLContainer postgres;

    @Autowired
    private GenericContainer<?> redisContainer;

    @Autowired
    private AvailabilityCache cache;

    @Autowired
    private AvailabilityQuery query;

    private final ExecutorService threads = Executors.newCachedThreadPool();

    private BookingApi a;
    private BookingApi b;
    private Catalog catalog;
    private TestUser student;
    private long main;
    private Instant ten;
    private Instant noon;

    @BeforeEach
    void startBothInstancesFromTheCatalog() {
        if (second == null) {
            second = startInstanceB();
        }
        catalog = fixture.reset();
        a = new BookingApi(port, tokens, fixture);
        b = new BookingApi(second.getEnvironment().getRequiredProperty("local.server.port", Integer.class), tokens, fixture);
        student = testUsers.student();
        main = catalog.room(MAIN);
        ten = fixture.at(1, "10:00");
        noon = fixture.at(1, "12:00");
    }

    @AfterEach
    void stopTheThreads() {
        threads.shutdownNow();
    }

    @AfterAll
    static void stopInstanceB() {
        if (second != null) {
            second.close();
            second = null;
        }
    }

    @Test
    void anAnswerOneInstanceCachedIsAHitOnTheOther() {
        double hitsOnB = count(second.getBean(MeterRegistry.class), "hit");
        double missesOnB = count(second.getBean(MeterRegistry.class), "miss");

        List<String> onA = free(a);
        List<String> onB = free(b);

        assertThat(onB).isEqualTo(onA);
        assertThat(count(second.getBean(MeterRegistry.class), "hit") - hitsOnB).isEqualTo(1);
        assertThat(count(second.getBean(MeterRegistry.class), "miss") - missesOnB).isZero();
    }

    @Test
    void aBookingOrACancellationOnOneInstanceInvalidatesTheRoomForTheOtherAtOnce() {
        assertThat(free(a)).contains("M1");
        assertThat(free(b)).contains("M1");

        TestUser booker = testUsers.student();
        long booked = b.booked(booker, seat("M1"), ten, noon);
        assertThat(free(a)).doesNotContain("M1");

        a.cancel(booker, booked).expect(200);
        assertThat(free(b)).contains("M1");
    }

    @Test
    void anAdministratorsChangeOnOneInstanceShowsOnTheOther() {
        TestUser admin = testUsers.admin();
        assertThat(free(a)).contains("M8");

        b.retireSeat(admin, seat("M8"), 0).expect(200);   // a fixture seat starts at version 0

        assertThat(free(a)).doesNotContain("M8");
    }

    @Test
    void theLifecycleJobOnOneInstanceInvalidatesForEveryInstance() {
        // Since 07:00 (the clock reads 07:30), not checked in to: due as a no-show since 07:15.
        fixture.insertReservation(testUsers.student().id(), seat("M1"), fixture.at(0, "07:00"), fixture.at(0, "10:00"),
                "CONFIRMED");
        Instant eight = fixture.at(0, "08:00");
        Instant nine = fixture.at(0, "09:00");
        assertThat(free(a, eight, nine)).doesNotContain("M1");

        TestLifecycle.runAt(second, clock.instant());

        assertThat(free(a, eight, nine)).contains("M1");
    }

    @Test
    void aLateWriteOnOneInstanceIsHarmlessWhenTheBookingThatOutdatesItCameFromTheOther() throws Exception {
        CountDownLatch queried = new CountDownLatch(1);
        CountDownLatch writeNow = new CountDownLatch(1);
        Future<Availability> reader = threads.submit(() -> cache.find(main, ten, noon, () -> {
            Availability answer = query.find(main, ten, noon);
            queried.countDown();
            await(writeNow);
            return answer;
        }));
        assertThat(queried.await(30, TimeUnit.SECONDS)).isTrue();

        b.booked(testUsers.student(), seat("M1"), ten, noon);
        writeNow.countDown();
        assertThat(reader.get(30, TimeUnit.SECONDS).response().availableSeats()).extracting(AvailableSeatResponse::label)
                .as("written late, from before the booking").contains("M1");

        assertThat(free(a)).doesNotContain("M1");
        assertThat(free(b)).doesNotContain("M1");
    }

    // ---- Helpers ----

    /**
     * The complete application once more, on the test context's containers and test clock, with its
     * own port, connection pools and cache. Command-line arguments, so they win over every other
     * source, as they would in a deployment.
     */
    private ConfigurableApplicationContext startInstanceB() {
        MutableClock sharedClock = clock;
        return new SpringApplicationBuilder(StudyRoomApplication.class)
                .initializers(context -> ((GenericApplicationContext) context).registerBean("testClock", MutableClock.class,
                        () -> sharedClock, definition -> definition.setPrimary(true)))
                .run("--server.port=0",
                        "--spring.datasource.url=" + postgres.getJdbcUrl(),
                        "--spring.datasource.username=" + postgres.getUsername(),
                        "--spring.datasource.password=" + postgres.getPassword(),
                        "--spring.data.redis.host=" + redisContainer.getHost(),
                        "--spring.data.redis.port=" + redisContainer.getMappedPort(RedisContainerConfiguration.REDIS_PORT),
                        "--studyroom.cache.enabled=true",
                        "--studyroom.lifecycle.enabled=false",
                        "--spring.application.name=study-room-reservation-b");
    }

    private List<String> free(BookingApi instance) {
        return free(instance, ten, noon);
    }

    private List<String> free(BookingApi instance, Instant start, Instant end) {
        return instance.availability(student, main, start, end).expect(200).read("$.availableSeats[*].label");
    }

    private long seat(String label) {
        return catalog.seat(MAIN, label);
    }

    private static double count(MeterRegistry registry, String result) {
        Counter counter = registry.find(AvailabilityCache.LOOKUPS_METRIC).tag("result", result).counter();
        return counter == null ? 0 : counter.count();
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(30, TimeUnit.SECONDS)) {
                throw new IllegalStateException("The test never released the latch");
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(interrupted);
        }
    }
}

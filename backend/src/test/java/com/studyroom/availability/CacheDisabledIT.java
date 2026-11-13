package com.studyroom.availability;

import static com.studyroom.support.BookingFixture.MAIN;
import static com.studyroom.support.BookingFixture.SPARE;
import static org.assertj.core.api.Assertions.assertThat;

import com.studyroom.cache.RedisCircuitBreaker;
import com.studyroom.reservation.TestLifecycle;
import com.studyroom.security.TokenService;
import com.studyroom.support.BookingApi;
import com.studyroom.support.BookingFixture;
import com.studyroom.support.BookingFixture.Catalog;
import com.studyroom.support.TestClockConfiguration;
import com.studyroom.support.TestcontainersConfiguration;
import com.studyroom.user.TestUsers;
import com.studyroom.user.TestUsers.TestUser;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * Caching off, the default, with Redis's address pointing at a listening socket that counts every
 * connection: the whole application runs as before Step 16 (availability, bookings, cancellations,
 * administrators' changes, the lifecycle job, health), none of the cache's parts exists, and not one
 * connection to Redis is ever opened. So nothing needs a Redis server while caching is off.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({TestcontainersConfiguration.class, TestClockConfiguration.class, TestUsers.class, BookingFixture.class})
class CacheDisabledIT {

    private static ConnectionCounter redisAddress;

    @LocalServerPort
    private int port;

    @Autowired
    private BookingFixture fixture;

    @Autowired
    private TestUsers testUsers;

    @Autowired
    private TokenService tokens;

    @Autowired
    private ApplicationContext context;

    @DynamicPropertySource
    static void redisWhereNothingMayConnect(DynamicPropertyRegistry registry) {
        redisAddress = ConnectionCounter.listen();
        registry.add("spring.data.redis.host", () -> "127.0.0.1");
        registry.add("spring.data.redis.port", () -> redisAddress.port());
    }

    @AfterAll
    static void stopListening() {
        redisAddress.close();
    }

    @Test
    void everythingWorksAsBeforeAndNothingEverConnectsToRedis() {
        Catalog catalog = fixture.reset();
        BookingApi api = new BookingApi(port, tokens, fixture);
        TestUser student = testUsers.student();
        TestUser admin = testUsers.admin();
        long main = catalog.room(MAIN);
        Instant ten = fixture.at(1, "10:00");
        Instant noon = fixture.at(1, "12:00");

        api.availability(student, main, ten, noon).expect(200);
        long booked = api.booked(student, catalog.seat(MAIN, "M1"), ten, noon);
        List<String> free = api.availability(student, main, ten, noon).expect(200).read("$.availableSeats[*].label");
        assertThat(free).doesNotContain("M1");
        api.cancel(student, booked).expect(200);
        api.retireSeat(admin, catalog.seat(MAIN, "M8"), 0).expect(200);
        api.client().patch("/api/v1/admin/rooms/" + catalog.room(SPARE), api.token(admin),
                Map.of("name", "Spare Room", "version", 0)).expect(200);
        TestLifecycle.runAt(context, fixture.clock().instant());
        api.client().get("/actuator/health", null).expect(200);

        List<String> after = api.availability(student, main, ten, noon).expect(200).read("$.availableSeats[*].label");
        assertThat(after).contains("M1").doesNotContain("M8");
        assertThat(redisAddress.connections()).as("connections to Redis").isZero();
    }

    @Test
    void noneOfTheCachesPartsExists() {
        assertThat(context.getBeansOfType(AvailabilityCache.class)).isEmpty();
        assertThat(context.getBeansOfType(AvailabilityInvalidation.class)).isEmpty();
        assertThat(context.getBeansOfType(RedisCircuitBreaker.class)).isEmpty();
        assertThat(context.getBean(AvailabilityService.class).isCaching()).isFalse();
    }

    /** A listening socket on the loopback interface that counts the connections made to it, and closes them. */
    private static final class ConnectionCounter implements AutoCloseable {

        private final ServerSocket server;
        private final AtomicInteger connections = new AtomicInteger();

        private ConnectionCounter(ServerSocket server) {
            this.server = server;
            Thread.ofPlatform().daemon().name("redis-connection-counter").start(() -> {
                while (!server.isClosed()) {
                    try (Socket connection = server.accept()) {
                        connections.incrementAndGet();
                    } catch (IOException closed) {
                        return;
                    }
                }
            });
        }

        static ConnectionCounter listen() {
            try {
                return new ConnectionCounter(new ServerSocket(0, 50, InetAddress.getLoopbackAddress()));
            } catch (IOException failure) {
                throw new UncheckedIOException(failure);
            }
        }

        int port() {
            return server.getLocalPort();
        }

        int connections() {
            return connections.get();
        }

        @Override
        public void close() {
            try {
                server.close();
            } catch (IOException ignored) {
                // Closed already.
            }
        }
    }
}

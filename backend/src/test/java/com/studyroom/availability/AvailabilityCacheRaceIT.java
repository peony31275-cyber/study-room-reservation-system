package com.studyroom.availability;

import static com.studyroom.support.BookingFixture.MAIN;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.studyroom.security.TokenService;
import com.studyroom.support.ApiClient.Reply;
import com.studyroom.support.BookingApi;
import com.studyroom.support.BookingFixture;
import com.studyroom.support.BookingFixture.Catalog;
import com.studyroom.support.CachedBookingApiTest;
import com.studyroom.support.HeldTransaction;
import com.studyroom.support.LockWaits;
import com.studyroom.support.Race;
import com.studyroom.user.TestUsers;
import com.studyroom.user.TestUsers.TestUser;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * The cache's races, staged deterministically: a miss whose query read PostgreSQL before a booking
 * committed, and whose write reaches Redis after the booking's invalidation (the late write), in
 * both orders; concurrent misses of one interval, which share one query; and free rounds of readers
 * racing a booking, after each of which every lookup reflects the booking. Each staged race holds the
 * request under test at a latch, or behind a lock, and checks where it waits; nothing sleeps.
 */
@CachedBookingApiTest
@Timeout(value = 2, unit = TimeUnit.MINUTES)
class AvailabilityCacheRaceIT {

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
    private AvailabilityQuery query;

    @Autowired
    private StringRedisTemplate redis;

    @Autowired
    private MeterRegistry meters;

    @Autowired
    private PostgreSQLContainer postgres;

    @Autowired
    private JdbcTemplate jdbc;

    private final ExecutorService threads = Executors.newCachedThreadPool();

    private BookingApi api;
    private Catalog catalog;
    private TestUser student;
    private long main;
    private Instant ten;
    private Instant noon;

    @BeforeEach
    void startFromTheCatalog() {
        catalog = fixture.reset();
        api = new BookingApi(port, tokens, fixture);
        student = testUsers.student();
        main = catalog.room(MAIN);
        ten = fixture.at(1, "10:00");
        noon = fixture.at(1, "12:00");
    }

    @AfterEach
    void stopTheThreads() {
        threads.shutdownNow();
    }

    @Test
    void aMissThatReadPostgresBeforeABookingCommittedCannotLeaveItsAnswerBehindTheInvalidation() throws Exception {
        CountDownLatch queried = new CountDownLatch(1);
        CountDownLatch writeNow = new CountDownLatch(1);
        // The reader misses, reads PostgreSQL (M1 free), and holds its answer before writing it.
        Future<Availability> reader = threads.submit(() -> cache.find(main, ten, noon, () -> {
            Availability answer = query.find(main, ten, noon);
            queried.countDown();
            awaitLatch(writeNow);
            return answer;
        }));
        assertThat(queried.await(30, TimeUnit.SECONDS)).isTrue();
        String readersGeneration = generation(main);

        // The booking commits and invalidates the room, before the reader's write.
        api.booked(testUsers.student(), seat("M1"), ten, noon);
        assertThat(generation(main)).isNotEqualTo(readersGeneration);
        writeNow.countDown();

        assertThat(labels(reader.get(30, TimeUnit.SECONDS))).as("the reader's own answer, from before the booking")
                .contains("M1");
        // The late write did happen: a naive cache keyed by the interval alone would now serve it.
        AvailabilityCache.Entry written = AvailabilityCache.JSON.readValue(
                redis.opsForValue().get(AvailabilityCache.entryKey(main, ten, noon)), AvailabilityCache.Entry.class);
        assertThat(written.generation()).isEqualTo(readersGeneration);
        assertThat(labels(written.availability())).contains("M1");
        // It carries a generation that's gone, so no lookup after the invalidation counts it.
        double misses = count("miss");
        double hits = count("hit");

        assertThat(free()).doesNotContain("M1");
        assertThat(free()).doesNotContain("M1");
        assertThat(count("miss") - misses).isEqualTo(1);
        assertThat(count("hit") - hits).as("the fresh answer, cached").isEqualTo(1);
    }

    @Test
    void aBookingThatCommitsBetweenAMissesGenerationAndItsQueryIsSeenOrMissedNeverHidden() throws Exception {
        CountDownLatch looked = new CountDownLatch(1);
        CountDownLatch queryNow = new CountDownLatch(1);
        // The reader misses and holds, before its query reads PostgreSQL.
        Future<Availability> reader = threads.submit(() -> cache.find(main, ten, noon, () -> {
            looked.countDown();
            awaitLatch(queryNow);
            return query.find(main, ten, noon);
        }));
        assertThat(looked.await(30, TimeUnit.SECONDS)).isTrue();

        api.booked(testUsers.student(), seat("M1"), ten, noon);
        queryNow.countDown();

        assertThat(labels(reader.get(30, TimeUnit.SECONDS))).as("its query came after the commit").doesNotContain("M1");
        double misses = count("miss");
        assertThat(free()).doesNotContain("M1");
        assertThat(count("miss") - misses).as("stored under the old generation: wasted, never wrong").isEqualTo(1);
    }

    @Test
    void concurrentMissesOfOneIntervalShareOneQuery() throws Exception {
        int readers = 8;
        double misses = count("miss");
        double coalesced = count("coalesced");
        try (HeldTransaction lock = HeldTransaction.begin(postgres)) {
            // Every query of reservations waits behind this lock: the first miss's query will.
            lock.execute("LOCK TABLE reservation IN ACCESS EXCLUSIVE MODE");
            List<Future<Reply>> replies = new ArrayList<>();
            for (int i = 0; i < readers; i++) {
                replies.add(threads.submit(() -> api.availability(student, main, ten, noon)));
            }
            LockWaits.awaitBlocked(postgres, 1, "SELECT DISTINCT seat_id FROM reservation");
            await().atMost(30, TimeUnit.SECONDS).until(() -> count("coalesced") - coalesced == readers - 1);
            assertThat(sessionsWaitingFor("SELECT DISTINCT seat_id FROM reservation"))
                    .as("one query for all of them").isEqualTo(1);

            lock.rollback();

            List<String> bodies = new ArrayList<>();
            for (Future<Reply> reply : replies) {
                bodies.add(reply.get(30, TimeUnit.SECONDS).expect(200).jsonString());
            }
            assertThat(bodies).hasSize(readers).containsOnly(bodies.getFirst());
        }
        assertThat(count("miss") - misses).isEqualTo(1);
        assertThat(count("coalesced") - coalesced).isEqualTo(readers - 1);
    }

    @Test
    void afterEveryRoundOfReadersRacingABookingEveryLookupReflectsTheBooking() throws Exception {
        List<String> labels = List.of("M1", "M2", "M3", "M4", "M5", "M6", "M7", "M8");
        for (String label : labels) {
            free();
            List<Supplier<Reply>> requests = new ArrayList<>();
            TestUser booker = testUsers.student();
            requests.add(() -> api.book(booker, seat(label), ten, noon));
            for (int i = 0; i < 7; i++) {
                requests.add(() -> api.availability(student, main, ten, noon));
            }

            Race.Result race = Race.run(requests);

            assertThat(race.replies().getFirst().status()).as(race.describe()).isEqualTo(201);
            assertThat(race.except(200)).as(race.describe()).hasSize(1);
            assertThat(free()).as("after round " + label).doesNotContain(label);
        }
        assertThat(free()).isEmpty();
    }

    // ---- Helpers ----

    private List<String> free() {
        return api.availability(student, main, ten, noon).expect(200).read("$.availableSeats[*].label");
    }

    private static List<String> labels(Availability availability) {
        return availability.response().availableSeats().stream().map(AvailableSeatResponse::label).toList();
    }

    private long seat(String label) {
        return catalog.seat(MAIN, label);
    }

    private String generation(long roomId) {
        return redis.opsForValue().get(AvailabilityCache.generationKey(roomId));
    }

    private double count(String result) {
        Counter counter = meters.find(AvailabilityCache.LOOKUPS_METRIC).tag("result", result).counter();
        return counter == null ? 0 : counter.count();
    }

    private int sessionsWaitingFor(String statementStart) {
        return jdbc.queryForObject("""
                SELECT count(*) FROM pg_stat_activity
                WHERE datname = current_database() AND wait_event_type = 'Lock' AND query ILIKE ? || '%'
                """, Integer.class, statementStart);
    }

    private static void awaitLatch(CountDownLatch latch) {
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

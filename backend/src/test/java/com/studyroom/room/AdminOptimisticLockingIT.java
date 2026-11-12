package com.studyroom.room;

import static org.assertj.core.api.Assertions.assertThat;

import com.jayway.jsonpath.DocumentContext;
import com.studyroom.security.TokenService;
import com.studyroom.support.ApiClient;
import com.studyroom.support.ApiClient.Reply;
import com.studyroom.support.SqlStatementRecorder;
import com.studyroom.support.TestcontainersConfiguration;
import com.studyroom.user.TestUsers;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.IntFunction;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Optimistic locking of the administrators' updates, over real HTTP and committed PostgreSQL
 * transactions: every write increments the version and answers with it; a stale version is refused
 * with 409 and changes nothing; of concurrent writers starting from the same version exactly one
 * wins; and a lost update that slips past the version check is still caught by the database.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({TestcontainersConfiguration.class, TestUsers.class, TestRooms.class, SqlStatementRecorder.Registration.class})
class AdminOptimisticLockingIT {

    private static final String ADMIN_ROOMS = "/api/v1/admin/rooms";
    private static final String ADMIN_SEATS = "/api/v1/admin/seats";
    private static final int CONTENDERS = 8;

    @LocalServerPort
    private int port;

    @Autowired
    private TestRooms testRooms;

    @Autowired
    private TestUsers testUsers;

    @Autowired
    private TokenService tokens;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private DataSource dataSource;

    private ApiClient api;
    private Map<String, Long> ids;
    private String admin;

    @BeforeEach
    void startFromTheFixture() {
        api = new ApiClient(port);
        ids = testRooms.reset();
        admin = ApiClient.tokenFor(tokens, testUsers.admin());
    }

    // ---- Versions ----

    @Test
    void everyWriteIncrementsTheVersionByOneAndAnswersWithIt() {
        long roomId = ids.get("G-201");
        long seatId = seatId(roomId, "A1");

        assertVersion(api.patch(ADMIN_ROOMS + "/" + roomId, admin, Map.of("name", "Group Study West", "version", 0)), roomId, 1);
        assertVersion(api.patch(ADMIN_ROOMS + "/" + roomId + "/status", admin, Map.of("active", false, "version", 1)), roomId, 2);
        assertVersion(api.patch(ADMIN_ROOMS + "/" + roomId, admin, Map.of("amenities", List.of(), "version", 2)), roomId, 3);
        assertVersion(api.patch(ADMIN_ROOMS + "/" + roomId + "/status", admin, Map.of("active", true, "version", 3)), roomId, 4);
        assertThat(api.get(ADMIN_ROOMS + "/" + roomId, admin).expect(200).read("$.version", Integer.class)).isEqualTo(4);

        DocumentContext relabeled = api.patch(ADMIN_SEATS + "/" + seatId, admin, Map.of("label", "W1", "version", 0)).expect(200);
        assertThat(relabeled.read("$.version", Long.class)).isEqualTo(1L).isEqualTo(seatVersion(seatId));
        DocumentContext retired = api.patch(ADMIN_SEATS + "/" + seatId, admin, Map.of("active", false, "version", 1)).expect(200);
        assertThat(retired.read("$.version", Long.class)).isEqualTo(2L).isEqualTo(seatVersion(seatId));
        assertThat(roomVersion(roomId)).as("a seat's changes don't change its room's version").isEqualTo(4L);
    }

    @Test
    void anAmenityChangeAloneIncrementsTheVersionAndTheUpdateTime() {
        long roomId = ids.get("G-201");
        Instant before = updatedAt(roomId);

        DocumentContext changed = api.patch(ADMIN_ROOMS + "/" + roomId, admin,
                Map.of("amenities", List.of("WHITEBOARD", "MONITOR"), "version", 0)).expect(200);

        assertThat(changed.read("$.version", Long.class)).isEqualTo(1L).isEqualTo(roomVersion(roomId));
        assertThat(updatedAt(roomId)).isAfter(before).isEqualTo(Instant.parse(changed.read("$.updatedAt", String.class)));
    }

    // ---- Stale versions ----

    @Test
    void aStaleRoomVersionIsRefusedAndChangesNothing() {
        long roomId = ids.get("G-201");
        api.patch(ADMIN_ROOMS + "/" + roomId, admin, Map.of("name", "First Change", "version", 0)).expect(200);

        DocumentContext problem = api.patch(ADMIN_ROOMS + "/" + roomId, admin, Map.of("name", "Second Change", "version", 0))
                .problem(409, "OPTIMISTIC_LOCK_CONFLICT");
        api.patch(ADMIN_ROOMS + "/" + roomId + "/status", admin, Map.of("active", false, "version", 0))
                .problem(409, "OPTIMISTIC_LOCK_CONFLICT");

        assertThat(problem.read("$.detail", String.class)).isEqualTo("Room " + roomId
                + " is at version 1, not 0: it was changed in the meantime. Reload it and apply the change again.");
        assertThat(jdbc.queryForMap("SELECT name, active, version FROM room WHERE id = ?", roomId))
                .isEqualTo(Map.of("name", "First Change", "active", true, "version", 1L));
    }

    @Test
    void aStaleVersionIsRefusedEvenWhenTheChangeWouldChangeNothing() {
        long roomId = ids.get("G-201");
        api.patch(ADMIN_ROOMS + "/" + roomId, admin, Map.of("name", "Renamed", "version", 0)).expect(200);

        api.patch(ADMIN_ROOMS + "/" + roomId, admin, Map.of("name", "Renamed", "version", 0)).problem(409, "OPTIMISTIC_LOCK_CONFLICT");
        api.patch(ADMIN_ROOMS + "/" + roomId, admin, Map.of("version", 0)).problem(409, "OPTIMISTIC_LOCK_CONFLICT");
    }

    @Test
    void aVersionTheRoomNeverHadIsRefused() {
        long roomId = ids.get("G-201");

        api.patch(ADMIN_ROOMS + "/" + roomId, admin, Map.of("name", "Renamed", "version", 99)).problem(409, "OPTIMISTIC_LOCK_CONFLICT");

        assertThat(roomVersion(roomId)).isZero();
    }

    @Test
    void aStaleSeatVersionIsRefusedAndChangesNothing() {
        long seatId = seatId(ids.get("G-201"), "A1");
        api.patch(ADMIN_SEATS + "/" + seatId, admin, Map.of("label", "W1", "version", 0)).expect(200);

        DocumentContext problem = api.patch(ADMIN_SEATS + "/" + seatId, admin, Map.of("active", false, "version", 0))
                .problem(409, "OPTIMISTIC_LOCK_CONFLICT");

        assertThat(problem.read("$.detail", String.class)).startsWith("Seat " + seatId + " is at version 1, not 0");
        assertThat(jdbc.queryForMap("SELECT label, active, version FROM seat WHERE id = ?", seatId))
                .isEqualTo(Map.of("label", "W1", "active", true, "version", 1L));
    }

    // ---- Concurrent writers ----

    @Test
    @Timeout(60)
    void ofConcurrentRoomUpdatesFromTheSameVersionExactlyOneWins() throws Exception {
        long roomId = ids.get("G-201");

        List<Reply> replies = concurrently(CONTENDERS, contender -> api.patch(ADMIN_ROOMS + "/" + roomId, admin,
                Map.of("name", "Contender " + contender, "version", 0)));

        List<Reply> winners = replies.stream().filter(reply -> reply.status() == 200).toList();
        assertThat(winners).hasSize(1);
        assertThat(replies).filteredOn(reply -> reply.status() != 200).hasSize(CONTENDERS - 1)
                .allSatisfy(reply -> reply.problem(409, "OPTIMISTIC_LOCK_CONFLICT"));
        String winnersName = winners.getFirst().expect(200).read("$.name", String.class);
        assertThat(jdbc.queryForMap("SELECT name, version FROM room WHERE id = ?", roomId))
                .isEqualTo(Map.of("name", winnersName, "version", 1L));
    }

    @Test
    @Timeout(60)
    void ofConcurrentSeatUpdatesFromTheSameVersionExactlyOneWins() throws Exception {
        long seatId = seatId(ids.get("G-201"), "A1");

        List<Reply> replies = concurrently(CONTENDERS, contender -> api.patch(ADMIN_SEATS + "/" + seatId, admin,
                Map.of("label", "Z" + contender, "version", 0)));

        List<Reply> winners = replies.stream().filter(reply -> reply.status() == 200).toList();
        assertThat(winners).hasSize(1);
        assertThat(replies).filteredOn(reply -> reply.status() != 200)
                .allSatisfy(reply -> reply.problem(409, "OPTIMISTIC_LOCK_CONFLICT"));
        assertThat(jdbc.queryForMap("SELECT label, version FROM seat WHERE id = ?", seatId))
                .isEqualTo(Map.of("label", winners.getFirst().expect(200).read("$.label", String.class), "version", 1L));
    }

    @Test
    @Timeout(60)
    void concurrentBatchesWithTheSameLabelsCreateTheSeatsExactlyOnce() throws Exception {
        long roomId = ids.get("G-202");
        Map<String, Object> batch = Map.of("seats", List.of(Map.of("label", "S1"), Map.of("label", "S2"), Map.of("label", "S3")));

        List<Reply> replies = concurrently(6, contender -> api.post(ADMIN_ROOMS + "/" + roomId + "/seats", admin, batch));

        assertThat(replies).filteredOn(reply -> reply.status() == 201).hasSize(1);
        assertThat(replies).filteredOn(reply -> reply.status() != 201).hasSize(5)
                .allSatisfy(reply -> reply.problem(409, "DUPLICATE_SEAT_LABEL"));
        assertThat(jdbc.queryForList("SELECT label FROM seat WHERE room_id = ? AND label LIKE 'S%' ORDER BY label",
                String.class, roomId)).containsExactly("S1", "S2", "S3");
    }

    /**
     * Both requests read version 0 and pass the version check before either writes: a row lock held
     * by the test makes their {@code UPDATE}s wait until both have got that far. Once it's released,
     * one {@code UPDATE ... WHERE version = 0} succeeds; the other finds version 1, matches no row, and
     * its request gets 409. Without {@code @Version} in the {@code UPDATE}, the second write would
     * silently overwrite the first.
     */
    @Test
    @Timeout(60)
    void aLostUpdateThatPassesTheVersionCheckIsStillCaughtByTheDatabase() throws Exception {
        long roomId = ids.get("G-201");
        List<CompletableFuture<Reply>> requests = new ArrayList<>();
        try (Connection lockHolder = dataSource.getConnection()) {
            lockHolder.setAutoCommit(false);
            try (PreparedStatement lock = lockHolder.prepareStatement("SELECT id FROM room WHERE id = ? FOR UPDATE")) {
                lock.setLong(1, roomId);
                lock.executeQuery().close();
            }
            for (String name : List.of("First Writer", "Second Writer")) {
                requests.add(CompletableFuture.supplyAsync(() ->
                        api.patch(ADMIN_ROOMS + "/" + roomId, admin, Map.of("name", name, "version", 0))));
            }
            awaitBlockedUpdates(2);
            lockHolder.commit();
        }

        List<Reply> replies = new ArrayList<>();
        for (CompletableFuture<Reply> request : requests) {
            replies.add(request.get(30, TimeUnit.SECONDS));
        }
        List<Reply> winners = replies.stream().filter(reply -> reply.status() == 200).toList();
        assertThat(winners).hasSize(1);
        Reply loser = replies.stream().filter(reply -> reply.status() != 200).findFirst().orElseThrow();
        assertThat(loser.problem(409, "OPTIMISTIC_LOCK_CONFLICT").read("$.detail", String.class))
                .as("the database caught it, not the version check")
                .isEqualTo("The resource was changed by someone else in the meantime. Reload it and try again.");
        assertThat(jdbc.queryForMap("SELECT name, version FROM room WHERE id = ?", roomId))
                .isEqualTo(Map.of("name", winners.getFirst().expect(200).read("$.name", String.class), "version", 1L));
    }

    // ---- Helpers ----

    /** Runs the calls at the same moment, each on its own thread, and returns every reply. */
    private static List<Reply> concurrently(int count, IntFunction<Reply> call) throws Exception {
        ExecutorService threads = Executors.newFixedThreadPool(count);
        try {
            CountDownLatch ready = new CountDownLatch(count);
            CountDownLatch start = new CountDownLatch(1);
            List<Future<Reply>> calls = new ArrayList<>();
            for (int contender = 1; contender <= count; contender++) {
                int number = contender;
                calls.add(threads.submit(() -> {
                    ready.countDown();
                    start.await();
                    return call.apply(number);
                }));
            }
            ready.await();
            start.countDown();
            List<Reply> replies = new ArrayList<>();
            for (Future<Reply> reply : calls) {
                replies.add(reply.get(30, TimeUnit.SECONDS));
            }
            return replies;
        } finally {
            threads.shutdownNow();
        }
    }

    /** Waits until this many sessions of this database wait on a lock while updating a room. */
    private void awaitBlockedUpdates(int count) throws InterruptedException {
        Instant deadline = Instant.now().plus(Duration.ofSeconds(15));
        while (Instant.now().isBefore(deadline)) {
            Integer waiting = jdbc.queryForObject("SELECT count(*) FROM pg_stat_activity WHERE datname = current_database() "
                    + "AND wait_event_type = 'Lock' AND query ILIKE 'update room%'", Integer.class);
            if (waiting != null && waiting >= count) {
                return;
            }
            Thread.sleep(20);
        }
        throw new AssertionError("The updates never both waited for the row lock");
    }

    private void assertVersion(Reply reply, long roomId, int expected) {
        assertThat(reply.expect(200).read("$.version", Long.class)).isEqualTo(expected);
        assertThat(roomVersion(roomId)).isEqualTo(expected);
    }

    private long seatId(long roomId, String label) {
        return jdbc.queryForObject("SELECT id FROM seat WHERE room_id = ? AND label = ?", Long.class, roomId, label);
    }

    private long roomVersion(long roomId) {
        return jdbc.queryForObject("SELECT version FROM room WHERE id = ?", Long.class, roomId);
    }

    private long seatVersion(long seatId) {
        return jdbc.queryForObject("SELECT version FROM seat WHERE id = ?", Long.class, seatId);
    }

    private Instant updatedAt(long roomId) {
        return jdbc.queryForObject("SELECT updated_at FROM room WHERE id = ?", Timestamp.class, roomId).toInstant();
    }
}

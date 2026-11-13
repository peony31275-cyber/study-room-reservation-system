package com.studyroom.reservation;

import static com.studyroom.support.BookingFixture.MAIN;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.studyroom.common.error.GlobalExceptionHandler;
import com.studyroom.security.TokenService;
import com.studyroom.support.ApiClient.Reply;
import com.studyroom.support.BookingApi;
import com.studyroom.support.BookingFixture;
import com.studyroom.support.BookingFixture.Catalog;
import com.studyroom.support.HeldTransaction;
import com.studyroom.support.LockWaits;
import com.studyroom.support.ReservationInvariants;
import com.studyroom.support.TestClockConfiguration;
import com.studyroom.support.TestcontainersConfiguration;
import com.studyroom.user.TestUsers;
import com.studyroom.user.TestUsers.TestUser;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Supplier;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * What requests get when the database's resources run out, over real HTTP against PostgreSQL: a
 * connection pool of 3, a 500 ms wait for a connection, a 5-second bound on lock waits, and a single
 * attempt per booking, so that every limit is reached quickly and on purpose. The test holds locks
 * on a connection of its own ({@link HeldTransaction}), outside the pool, and watches lock waits on
 * connections of their own too ({@link LockWaits#awaitBlocked(PostgreSQLContainer, int, String)}):
 * the pool is often fully taken.
 *
 * <ul>
 *   <li><strong>Exhaustion is a 503, and temporary.</strong> While every connection is held by a
 *       booking waiting for a lock, any request that needs one, wherever it asks (the access token's
 *       account lookup in the security filters, a login, a booking), gets 503 {@code SERVER_BUSY}
 *       with {@code Retry-After} after the wait: never a 409, which would claim a decision, nor a
 *       500. The liveness probe, which needs no database, stays UP. Once the lock is released, the
 *       waiting bookings are decided as usual, and the pool serves requests again.</li>
 *   <li><strong>A lock held for too long doesn't keep the pool.</strong> Bookings waiting for it give
 *       up after the lock timeout (503 {@code TEMPORARILY_UNAVAILABLE}, SQLSTATE {@code 55P03}, not
 *       retried), and their connections go back to the pool while the lock is still held.</li>
 *   <li><strong>Retries that run out are a 503 too,</strong> after a real deadlock.</li>
 * </ul>
 *
 * <p>The class has a context, and so a database container, of its own, closed afterwards
 * ({@link DirtiesContext}). These settings are for this test only; the application's are in
 * {@code application.yml}.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.datasource.hikari.maximum-pool-size=3",
        "spring.datasource.hikari.connection-timeout=500",
        "studyroom.booking.lock-timeout=5s",
        "studyroom.booking.retry.max-attempts=1"})
@Import({TestcontainersConfiguration.class, TestClockConfiguration.class, TestUsers.class, BookingFixture.class})
@DirtiesContext
@Timeout(120)
class ConstrainedResourcesIT {

    private static final int POOL = 3;
    private static final String LOGIN = "/api/v1/auth/login";

    @LocalServerPort
    private int port;

    @Autowired
    private BookingFixture fixture;

    @Autowired
    private TestUsers testUsers;

    @Autowired
    private TokenService tokens;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private PostgreSQLContainer postgres;

    @Autowired
    private MeterRegistry meters;

    @Autowired
    private BookingPolicy policy;

    private BookingApi api;
    private Catalog catalog;
    private Instant ten;
    private Instant noon;
    private final ExecutorService background = Executors.newCachedThreadPool();
    private final ListAppender<ILoggingEvent> handlerLog = new ListAppender<>();
    private final ListAppender<ILoggingEvent> retryLog = new ListAppender<>();

    @BeforeEach
    void startFromTheCatalog() {
        catalog = fixture.reset();
        api = new BookingApi(port, tokens, fixture);
        ten = fixture.at(1, "10:00");
        noon = fixture.at(1, "12:00");
        attach(GlobalExceptionHandler.class, handlerLog);
        attach(TransientFailureRetry.class, retryLog);
    }

    @AfterEach
    void stopBackgroundThreadsAndListening() {
        background.shutdownNow();
        ((Logger) LoggerFactory.getLogger(GlobalExceptionHandler.class)).detachAppender(handlerLog);
        ((Logger) LoggerFactory.getLogger(TransientFailureRetry.class)).detachAppender(retryLog);
    }

    // ---- Exhaustion and recovery ----

    @Test
    void whileBlockedBookingsHoldEveryConnectionOtherRequestsGet503AndThePoolRecoversOnceTheyAreDecided() throws Exception {
        long seat = seat("M1");
        TestUser other = testUsers.student();
        double timeoutsBefore = poolTimeouts();
        List<CompletableFuture<Reply>> blocked = new ArrayList<>();
        try (HeldTransaction holder = HeldTransaction.begin(postgres)) {
            holder.execute("SELECT id FROM seat WHERE id = ? FOR NO KEY UPDATE", seat);
            for (TestUser student : students(POOL)) {
                blocked.add(inBackground(() -> api.book(student, seat, ten, noon)));
            }
            // Each holds one of the pool's connections while it waits for the seat.
            LockWaits.awaitBlocked(postgres, POOL, "SELECT * FROM seat");

            // Every request that needs a connection now waits 500 ms for one, then gets a 503: the access
            // token's account lookup, in the security filters; a login, in its controller; a booking.
            CompletableFuture<Reply> list = inBackground(() -> api.get(other, BookingApi.MY_RESERVATIONS));
            CompletableFuture<Reply> login = inBackground(() -> login(other));
            CompletableFuture<Reply> booking = inBackground(() -> api.book(other, seat("M2"), ten, noon));
            for (CompletableFuture<Reply> refused : List.of(list, login, booking)) {
                assertServerBusy(refused.get(30, SECONDS));
            }
            // The liveness probe needs no connection: an exhausted pool must not get the application restarted.
            assertThat(api.client().get("/actuator/health/liveness", null).expect(200).read("$.status", String.class))
                    .isEqualTo("UP");
            holder.rollback();

            List<Reply> decided = new ArrayList<>();
            for (CompletableFuture<Reply> waiting : blocked) {
                decided.add(waiting.get(30, SECONDS));
            }
            assertThat(decided).as("the blocked bookings are decided as usual").filteredOn(reply -> reply.status() == 201)
                    .hasSize(1);
            assertThat(decided).filteredOn(reply -> reply.status() != 201)
                    .allSatisfy(reply -> reply.problem(409, "SEAT_ALREADY_RESERVED"));
        }

        // The pool serves requests again.
        api.get(other, BookingApi.MY_RESERVATIONS).expect(200);
        login(other).expect(200);
        api.book(other, seat("M2"), ten, noon).expect(201);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM reservation", Integer.class)).as("one per 201").isEqualTo(2);
        assertThat(poolTimeouts() - timeoutsBefore).as("the pool counted its timeouts").isGreaterThanOrEqualTo(3);
        assertThat(handlerLog.list).extracting(ILoggingEvent::getFormattedMessage)
                .anyMatch(message -> message.endsWith("got no database connection in time: the connection pool is exhausted"));
        new ReservationInvariants(jdbc, policy).assertHold(fixture.clock().instant());
    }

    /**
     * Twenty bookings of one seat while a lock on it is held: three get a connection and wait for the
     * lock; the other seventeen get none within 500 ms and are answered 503, whether they were still
     * at the account lookup or already at the booking. Released, the three are decided as usual: one
     * 201, two 409. The tally is exact: {201=1, 409=2, 503=17}.
     */
    @Test
    void ofABurstLargerThanThePoolTheExcessGets503AndTheRestIsDecidedAsUsual() throws Exception {
        long seat = seat("M1");
        List<CompletableFuture<Reply>> bookings = new ArrayList<>();
        CountDownLatch answered = new CountDownLatch(20 - POOL);
        try (HeldTransaction holder = HeldTransaction.begin(postgres)) {
            holder.execute("SELECT id FROM seat WHERE id = ? FOR NO KEY UPDATE", seat);
            for (TestUser student : students(20)) {
                CompletableFuture<Reply> booking = inBackground(() -> api.book(student, seat, ten, noon));
                booking.whenComplete((reply, failure) -> answered.countDown());
                bookings.add(booking);
            }
            LockWaits.awaitBlocked(postgres, POOL, "SELECT * FROM seat");
            assertThat(answered.await(30, SECONDS)).as("the excess is answered while the lock is still held").isTrue();
            List<Reply> excess = bookings.stream().filter(CompletableFuture::isDone).map(CompletableFuture::join).toList();
            assertThat(excess).hasSize(20 - POOL).allSatisfy(ConstrainedResourcesIT::assertServerBusy);
            holder.rollback();
        }

        Map<String, Long> tally = new TreeMap<>();
        for (CompletableFuture<Reply> booking : bookings) {
            Reply reply = booking.get(30, SECONDS);
            tally.merge(reply.status() + (reply.code() == null ? "" : " " + reply.code()), 1L, Long::sum);
        }
        LoggerFactory.getLogger(ConstrainedResourcesIT.class).info("Burst of 20 on a pool of {}: {}", POOL, tally);
        assertThat(tally).isEqualTo(Map.of("201", 1L, "409 SEAT_ALREADY_RESERVED", 2L, "503 SERVER_BUSY", 17L));
        assertThat(fixture.activeReservationsOnSeat(seat)).isOne();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM reservation", Integer.class)).isOne();
    }

    // ---- A lock held for too long ----

    @Test
    void bookingsWaitingForALockHeldTooLongGiveUpAtTheLockTimeoutAndGiveTheirConnectionsBack() throws Exception {
        long seat = seat("M1");
        TestUser other = testUsers.student();
        try (HeldTransaction holder = HeldTransaction.begin(postgres)) {
            // Held for the whole test, like a transaction that stalled.
            holder.execute("SELECT id FROM seat WHERE id = ? FOR NO KEY UPDATE", seat);
            List<CompletableFuture<Reply>> waiting = new ArrayList<>();
            for (TestUser student : students(POOL)) {
                waiting.add(inBackground(() -> api.book(student, seat, ten, noon)));
            }
            LockWaits.awaitBlocked(postgres, POOL, "SELECT * FROM seat");
            assertServerBusy(api.get(other, BookingApi.MY_RESERVATIONS));

            for (CompletableFuture<Reply> booking : waiting) {
                Reply reply = booking.get(30, SECONDS);
                reply.problem(503, "TEMPORARILY_UNAVAILABLE");
                assertThat(reply.headers().firstValue(HttpHeaders.RETRY_AFTER)).hasValue("1");
            }
            // The lock is still held, but its waiters have left, and with them their connections.
            api.get(other, BookingApi.MY_RESERVATIONS).expect(200);
            api.book(other, seat("M2"), ten, noon).expect(201);
            holder.rollback();
        }
        assertThat(handlerLog.list).filteredOn(event -> event.getLevel() == Level.WARN)
                .extracting(ILoggingEvent::getFormattedMessage)
                .filteredOn(message -> message.endsWith("was aborted by PostgreSQL for a transient reason: SQLSTATE=55P03"))
                .hasSize(POOL);
        assertThat(retryLog.list).as("a lock timeout isn't retried").isEmpty();
        assertThat(jdbc.queryForList("SELECT seat_id FROM reservation", Long.class)).containsExactly(seat("M2"));
    }

    /**
     * The bound covers a booking's very first lock too: the statement that locks the student's row sets
     * it before it waits for the row ({@code UserService.lockAccount(long, Duration)}). With that row
     * held by another transaction, the booking gives up after the lock timeout instead of waiting for
     * as long as the other transaction takes.
     */
    @Test
    void aBookingWaitingForItsStudentsOwnRowGivesUpAtTheLockTimeoutToo() throws Exception {
        TestUser student = testUsers.student();
        try (HeldTransaction holder = HeldTransaction.begin(postgres)) {
            holder.execute("SELECT id FROM app_user WHERE id = ? FOR NO KEY UPDATE", student.id());
            CompletableFuture<Reply> booking = inBackground(() -> api.book(student, seat("M1"), ten, noon));
            LockWaits.awaitBlocked(postgres, 1, "SELECT id, role, enabled FROM app_user");

            Reply reply = booking.get(30, SECONDS);
            reply.problem(503, "TEMPORARILY_UNAVAILABLE");
            assertThat(reply.headers().firstValue(HttpHeaders.RETRY_AFTER)).hasValue("1");
            holder.rollback();
        }
        assertThat(handlerLog.list).extracting(ILoggingEvent::getFormattedMessage)
                .filteredOn(message -> message.endsWith("was aborted by PostgreSQL for a transient reason: SQLSTATE=55P03"))
                .hasSize(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM reservation", Integer.class)).isZero();
    }

    // ---- Retries that run out ----

    /**
     * A booking that's the victim of a real deadlock, with its single attempt spent (in this context:
     * {@code max-attempts=1}): 503 {@code TEMPORARILY_UNAVAILABLE} with {@code Retry-After}, nothing
     * written, and the failure counted as exhausted. The application default allows three attempts.
     */
    @Test
    void aDeadlockVictimWhoseAttemptsHaveRunOutGets503AndLeavesNothing() throws Exception {
        TestUser student = testUsers.student();
        long seat = seat("M1");
        double exhaustedBefore = transientFailures("exhausted");
        try (HeldTransaction writer = HeldTransaction.begin(postgres)) {
            writer.execute("SET LOCAL deadlock_timeout = '60s'");
            writer.execute("SELECT id FROM seat WHERE id = ? FOR NO KEY UPDATE", seat);
            CompletableFuture<Reply> booking = inBackground(() -> api.book(student, seat, ten, noon));
            LockWaits.awaitBlocked(postgres, 1, "SELECT * FROM seat");
            CompletableFuture<Integer> writerLocksStudent = inBackground(
                    () -> writer.execute("SELECT id FROM app_user WHERE id = ? FOR NO KEY UPDATE", student.id()));

            Reply reply = booking.get(30, SECONDS);
            reply.problem(503, "TEMPORARILY_UNAVAILABLE");
            assertThat(reply.headers().firstValue(HttpHeaders.RETRY_AFTER)).hasValue("1");
            assertThat(reply.body()).doesNotContain("deadlock", "40P01");
            assertThat(writerLocksStudent.get(30, SECONDS)).as("the writer survived the deadlock").isOne();
            writer.rollback();
        }
        assertThat(retryLog.list).extracting(ILoggingEvent::getFormattedMessage)
                .containsExactly("Booking failed with SQLSTATE 40P01 on attempt 1 of 1; giving up");
        assertThat(transientFailures("exhausted") - exhaustedBefore).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM reservation", Integer.class)).isZero();
    }

    // ---- Helpers ----

    /** A 503 that tells the client the server was too busy, and when to come back; nothing of the pool. */
    private static void assertServerBusy(Reply reply) {
        reply.problem(503, "SERVER_BUSY");
        assertThat(reply.headers().firstValue(HttpHeaders.RETRY_AFTER)).hasValue("2");
        assertThat(reply.headers().firstValue(HttpHeaders.WWW_AUTHENTICATE)).as("the token is fine").isEmpty();
        assertThat(reply.body()).doesNotContain("studyroom-db", "Connection", "total=", "Hikari", "JDBC", "SQL");
    }

    private Reply login(TestUser user) {
        return api.client().post(LOGIN, null, Map.of("email", user.email(), "password", user.password()));
    }

    private List<TestUser> students(int count) {
        return IntStream.range(0, count).mapToObj(n -> testUsers.student()).toList();
    }

    private long seat(String label) {
        return catalog.seat(MAIN, label);
    }

    private <T> CompletableFuture<T> inBackground(Supplier<T> task) {
        return CompletableFuture.supplyAsync(task, background);
    }

    private double poolTimeouts() {
        return meters.find("hikaricp.connections.timeout").counters().stream().mapToDouble(Counter::count).sum();
    }

    private double transientFailures(String outcome) {
        return meters.find(TransientFailureRetry.FAILURES_METRIC).tag("outcome", outcome).counters().stream()
                .mapToDouble(Counter::count).sum();
    }

    private static void attach(Class<?> source, ListAppender<ILoggingEvent> appender) {
        appender.start();
        ((Logger) LoggerFactory.getLogger(source)).addAppender(appender);
    }
}

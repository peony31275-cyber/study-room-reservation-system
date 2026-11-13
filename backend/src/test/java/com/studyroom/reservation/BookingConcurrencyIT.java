package com.studyroom.reservation;

import static com.studyroom.support.BookingFixture.MAIN;
import static com.studyroom.support.BookingFixture.utc;
import static java.util.stream.Collectors.counting;
import static java.util.stream.Collectors.groupingBy;
import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.studyroom.security.TokenService;
import com.studyroom.support.ApiClient.Reply;
import com.studyroom.support.BookingApi;
import com.studyroom.support.BookingApiTest;
import com.studyroom.support.BookingFixture;
import com.studyroom.support.BookingFixture.Catalog;
import com.studyroom.support.HeldTransaction;
import com.studyroom.support.LockWaits;
import com.studyroom.user.TestUsers;
import com.studyroom.user.TestUsers.TestUser;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * The booking workflow under concurrency, over real HTTP against PostgreSQL: requests released
 * together, a deadlock and its retry, bookings racing deactivations in both orders, a writer that
 * ignores the lock order, and concurrent changes of one reservation.
 *
 * <ul>
 *   <li><strong>Free races</strong> release {@value #CONTENDERS} requests at once (fewer than the
 *       pool's 20 connections). Whatever the interleaving, the outcome must hold: exactly the right
 *       number of 201s, every other request refused with the right 409, no 5xx, and the database
 *       agreeing. Each race logs its tally and how long it took on this machine.</li>
 *   <li><strong>Staged races</strong> fix the interleaving. The test holds a lock on a connection of
 *       its own ({@link HeldTransaction}) and waits, through {@code pg_stat_activity}
 *       ({@link LockWaits}), until the requests under test are blocked exactly where intended. To
 *       stop a request after it has taken its row locks, the test locks the whole
 *       {@code reservation} table ({@code ACCESS EXCLUSIVE}): the request then waits at its first
 *       statement that reads reservations, holding everything it locked before. No outcome depends
 *       on timing.</li>
 * </ul>
 *
 * <p>This is the booking API's first concurrency suite; the larger one, with bursts of many more
 * requests, is Step 14.
 */
@BookingApiTest
@Timeout(120)
class BookingConcurrencyIT {

    private static final org.slf4j.Logger log = LoggerFactory.getLogger(BookingConcurrencyIT.class);
    private static final int CONTENDERS = 8;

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

    private BookingApi api;
    private Catalog catalog;
    private Instant ten;
    private Instant noon;
    private Duration lastRace = Duration.ZERO;
    /** Threads of their own for requests that block, never the common pool, whose size depends on the machine. */
    private final ExecutorService background = Executors.newCachedThreadPool();

    @BeforeEach
    void startFromTheCatalog() {
        catalog = fixture.reset();
        api = new BookingApi(port, tokens, fixture);
        ten = fixture.at(1, "10:00");
        noon = fixture.at(1, "12:00");
    }

    // ---- Free races ----

    @Test
    void concurrentBookingsOfOneSeatCommitExactlyOneAndRefuseTheOthersWith409() throws Exception {
        long seat = seat("M1");
        List<TestUser> students = IntStream.range(0, CONTENDERS).mapToObj(i -> testUsers.student()).toList();

        List<Reply> replies = race(students.stream()
                .<Supplier<Reply>>map(student -> () -> api.book(student, seat, ten, noon)).toList());

        report("one seat and slot, " + CONTENDERS + " students", replies);
        assertThat(replies).filteredOn(reply -> reply.status() == 201).hasSize(1);
        assertThat(replies).filteredOn(reply -> reply.status() != 201).hasSize(CONTENDERS - 1)
                .allSatisfy(reply -> reply.problem(409, "SEAT_ALREADY_RESERVED"));
        assertThat(fixture.activeReservationsOnSeat(seat)).isEqualTo(1);
    }

    @Test
    void oneStudentsSimultaneousBookingsOfDifferentSeatsCommitExactlyOne() throws Exception {
        TestUser student = testUsers.student();

        List<Reply> replies = race(IntStream.rangeClosed(1, CONTENDERS)
                .<Supplier<Reply>>mapToObj(n -> () -> api.book(student, seat("M" + n), ten, noon)).toList());

        report("one student on " + CONTENDERS + " seats", replies);
        assertThat(replies).filteredOn(reply -> reply.status() == 201).hasSize(1);
        assertThat(replies).filteredOn(reply -> reply.status() != 201).hasSize(CONTENDERS - 1)
                .allSatisfy(reply -> reply.problem(409, "OVERLAPPING_RESERVATION"));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM reservation WHERE user_id = ?", Integer.class, student.id()))
                .isOne();
    }

    @Test
    void oneStudentsSimultaneousBookingsNeverExceedTheQuota() throws Exception {
        TestUser student = testUsers.student();

        // Eight slots over four days, none overlapping another, all within the horizon: only the quota can refuse.
        List<Reply> replies = race(IntStream.range(0, CONTENDERS).<Supplier<Reply>>mapToObj(n -> () -> {
            String start = n % 2 == 0 ? "10:00" : "14:00";
            String end = n % 2 == 0 ? "11:00" : "15:00";
            return api.book(student, seat("M1"), fixture.at(1 + n / 2, start), fixture.at(1 + n / 2, end));
        }).toList());

        report("one student, " + CONTENDERS + " slots", replies);
        assertThat(replies).filteredOn(reply -> reply.status() == 201).hasSize(3);
        assertThat(replies).filteredOn(reply -> reply.status() != 201).hasSize(CONTENDERS - 3)
                .allSatisfy(reply -> reply.problem(409, "RESERVATION_LIMIT_REACHED"));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM reservation WHERE user_id = ?", Integer.class, student.id()))
                .isEqualTo(3);
    }

    @Test
    void ofConcurrentCancellationsOfOneReservationExactlyOneIsRecorded() throws Exception {
        TestUser student = testUsers.student();
        long id = api.booked(student, seat("M1"), ten, noon);

        List<Reply> replies = race(IntStream.range(0, CONTENDERS)
                .<Supplier<Reply>>mapToObj(i -> () -> api.cancel(student, id)).toList());

        report("one reservation, " + CONTENDERS + " cancellations", replies);
        assertThat(replies).filteredOn(reply -> reply.status() == 200).hasSize(1);
        // Refused by its version if it read the row before the winner committed, by its status if after.
        assertThat(replies).filteredOn(reply -> reply.status() != 200).hasSize(CONTENDERS - 1)
                .allSatisfy(reply -> assertThat(reply.status()).isEqualTo(409))
                .extracting(Reply::code).isSubsetOf("OPTIMISTIC_LOCK_CONFLICT", "RESERVATION_NOT_CANCELLABLE");
        assertThat(fixture.row(id)).containsEntry("status", "CANCELLED").containsEntry("version", 1L);
    }

    // ---- A deadlock, and the retry ----

    /**
     * A writer that takes the seat's lock first and the student's second, the reverse of a booking,
     * deadlocks with it. The booking waits for the seat; the writer then waits for the student's row,
     * which the booking holds. PostgreSQL's deadlock detector runs in the session whose wait passes
     * {@code deadlock_timeout} first; the writer's is set far above the booking's, so that's the
     * booking's: it's aborted with {@code 40P01}, its locks are released, and the writer goes on.
     * The booking is retried in a new transaction, waits for the writer this time, and succeeds once
     * the writer ends. The client sees a single 201.
     */
    @Test
    void aBookingAbortedAsADeadlockVictimIsRetriedInANewTransactionAndSucceeds() throws Exception {
        TestUser student = testUsers.student();
        long seat = seat("M1");
        Logger retryLog = (Logger) LoggerFactory.getLogger(TransientFailureRetry.class);
        ListAppender<ILoggingEvent> retries = new ListAppender<>();
        retries.start();
        retryLog.addAppender(retries);
        try (HeldTransaction writer = HeldTransaction.begin(postgres)) {
            writer.execute("SET LOCAL deadlock_timeout = '60s'");
            writer.execute("SELECT id FROM seat WHERE id = ? FOR NO KEY UPDATE", seat);
            CompletableFuture<Reply> booking = inBackground(() -> api.book(student, seat, ten, noon));
            // The booking holds the student's row and the room's, and waits for the seat.
            LockWaits.awaitBlocked(jdbc, 1, "SELECT * FROM seat");

            CompletableFuture<Integer> writerLocksStudent = inBackground(
                    () -> writer.execute("SELECT id FROM app_user WHERE id = ? FOR NO KEY UPDATE", student.id()));
            assertThat(writerLocksStudent.get(30, TimeUnit.SECONDS)).as("the writer survived the deadlock").isOne();

            // The retry, in a new transaction, now waits for the student's row, which the writer holds.
            LockWaits.awaitBlocked(jdbc, 1, "SELECT id, role, enabled FROM app_user");
            assertThat(booking).isNotDone();
            writer.rollback();

            booking.get(30, TimeUnit.SECONDS).expect(201);
        } finally {
            retryLog.detachAppender(retries);
        }
        assertThat(retries.list).extracting(ILoggingEvent::getFormattedMessage)
                .anyMatch(message -> message.startsWith("Booking failed with SQLSTATE 40P01 on attempt 1 of 3; retrying"));
        assertThat(fixture.activeReservationsOnSeat(seat)).isOne();
    }

    // ---- Bookings and deactivations ----

    @Test
    void aBookingHoldingTheRoomMakesItsDeactivationWaitThenRefuse() throws Exception {
        TestUser admin = testUsers.admin();
        long room = catalog.room(MAIN);
        try (HeldTransaction gate = lockReservationTable()) {
            CompletableFuture<Reply> booking = inBackground(() -> api.book(testUsers.student(), seat("M1"), ten, noon));
            // It holds the student, the room (shared) and the seat, and waits at its quota count.
            LockWaits.awaitBlocked(jdbc, 1, "SELECT count(*) FROM reservation");
            CompletableFuture<Reply> deactivation = inBackground(() -> api.deactivateRoom(admin, room, 0));
            LockWaits.awaitBlocked(jdbc, 1, "SELECT * FROM room WHERE id");
            gate.rollback();

            booking.get(30, TimeUnit.SECONDS).expect(201);
            deactivation.get(30, TimeUnit.SECONDS).problem(409, "ROOM_HAS_ACTIVE_RESERVATIONS");
        }
        assertThat(jdbc.queryForMap("SELECT active, version FROM room WHERE id = ?", room))
                .isEqualTo(Map.of("active", true, "version", 0L));
    }

    @Test
    void aDeactivationHoldingTheRoomMakesTheBookingWaitThenFindNoSeat() throws Exception {
        TestUser admin = testUsers.admin();
        long room = catalog.room(MAIN);
        try (HeldTransaction gate = lockReservationTable()) {
            CompletableFuture<Reply> deactivation = inBackground(() -> api.deactivateRoom(admin, room, 0));
            // It holds the room, and waits at its look for reservations.
            LockWaits.awaitBlocked(jdbc, 1, "SELECT EXISTS");
            CompletableFuture<Reply> booking = inBackground(() -> api.book(testUsers.student(), seat("M1"), ten, noon));
            LockWaits.awaitBlocked(jdbc, 1, "SELECT * FROM room");
            gate.rollback();

            deactivation.get(30, TimeUnit.SECONDS).expect(200);
            booking.get(30, TimeUnit.SECONDS).problem(404, "RESOURCE_NOT_FOUND");
        }
        assertThat(fixture.reservationCount()).isZero();
        assertThat(jdbc.queryForObject("SELECT active FROM room WHERE id = ?", Boolean.class, room)).isFalse();
    }

    @Test
    void aBookingHoldingTheSeatMakesItsRetirementWaitThenRefuse() throws Exception {
        TestUser admin = testUsers.admin();
        long seat = seat("M1");
        try (HeldTransaction gate = lockReservationTable()) {
            CompletableFuture<Reply> booking = inBackground(() -> api.book(testUsers.student(), seat, ten, noon));
            LockWaits.awaitBlocked(jdbc, 1, "SELECT count(*) FROM reservation");
            CompletableFuture<Reply> retirement = inBackground(() -> api.retireSeat(admin, seat, 0));
            LockWaits.awaitBlocked(jdbc, 1, "SELECT * FROM seat");
            gate.rollback();

            booking.get(30, TimeUnit.SECONDS).expect(201);
            retirement.get(30, TimeUnit.SECONDS).problem(409, "SEAT_HAS_ACTIVE_RESERVATIONS");
        }
        assertThat(jdbc.queryForMap("SELECT active, version FROM seat WHERE id = ?", seat))
                .isEqualTo(Map.of("active", true, "version", 0L));
    }

    @Test
    void aRetirementHoldingTheSeatMakesTheBookingWaitThenFindNoSeat() throws Exception {
        TestUser admin = testUsers.admin();
        long seat = seat("M1");
        try (HeldTransaction gate = lockReservationTable()) {
            CompletableFuture<Reply> retirement = inBackground(() -> api.retireSeat(admin, seat, 0));
            LockWaits.awaitBlocked(jdbc, 1, "SELECT EXISTS");
            CompletableFuture<Reply> booking = inBackground(() -> api.book(testUsers.student(), seat, ten, noon));
            // It holds the student and the room, and waits for the seat.
            LockWaits.awaitBlocked(jdbc, 1, "SELECT * FROM seat");
            gate.rollback();

            retirement.get(30, TimeUnit.SECONDS).expect(200);
            booking.get(30, TimeUnit.SECONDS).problem(404, "RESOURCE_NOT_FOUND");
        }
        assertThat(fixture.reservationCount()).isZero();
        assertThat(jdbc.queryForObject("SELECT active FROM seat WHERE id = ?", Boolean.class, seat)).isFalse();
    }

    @Test
    void bookingsOfOtherSeatsInTheRoomDoNotWaitForEachOther() throws Exception {
        long seat = seat("M1");
        try (HeldTransaction gate = lockReservationTable()) {
            // A booking stopped while it holds the room's shared lock and seat M1's.
            CompletableFuture<Reply> stopped = inBackground(() -> api.book(testUsers.student(), seat, ten, noon));
            LockWaits.awaitBlocked(jdbc, 1, "SELECT count(*) FROM reservation");
            // Another booking in the room gets the room's lock too, and seat M2's: it stops at the same place.
            CompletableFuture<Reply> other = inBackground(() -> api.book(testUsers.student(), seat("M2"), ten, noon));
            LockWaits.awaitBlocked(jdbc, 2, "SELECT count(*) FROM reservation");
            gate.rollback();

            stopped.get(30, TimeUnit.SECONDS).expect(201);
            other.get(30, TimeUnit.SECONDS).expect(201);
        }
    }

    // ---- The constraint decides ----

    /**
     * A writer that ignores the lock order, inserting a conflicting reservation without locking the
     * seat, is still stopped by the exclusion constraint. The booking gets every lock, then its
     * insert finds the uncommitted row and waits for it: refused if it commits, through if not.
     */
    @ParameterizedTest(name = "the other writer commits: {0}")
    @ValueSource(booleans = {true, false})
    void aWriterThatSkipsTheLocksIsStillStoppedByTheExclusionConstraint(boolean writerCommits) throws Exception {
        TestUser other = testUsers.student();
        long seat = seat("M1");
        CompletableFuture<Reply> booking;
        try (HeldTransaction writer = HeldTransaction.begin(postgres)) {
            Instant now = fixture.clock().instant().truncatedTo(ChronoUnit.MICROS);
            writer.execute("""
                    INSERT INTO reservation (user_id, seat_id, start_time, end_time, status, created_at, updated_at)
                    VALUES (?, ?, ?, ?, 'CONFIRMED', ?, ?)
                    """, other.id(), seat, utc(ten), utc(noon), utc(now), utc(now));
            booking = inBackground(() -> api.book(testUsers.student(), seat, fixture.at(1, "11:00"), noon));
            LockWaits.awaitBlocked(jdbc, 1, "insert into reservation");
            if (writerCommits) {
                writer.commit();
            } else {
                writer.rollback();
            }
            Reply reply = booking.get(30, TimeUnit.SECONDS);
            if (writerCommits) {
                reply.problem(409, "SEAT_ALREADY_RESERVED");
            } else {
                reply.expect(201);
            }
        }
        assertThat(fixture.activeReservationsOnSeat(seat)).isOne();
    }

    /** A booking of a slot whose cancellation is still uncommitted waits for the cancellation's outcome. */
    @ParameterizedTest(name = "the cancellation commits: {0}")
    @ValueSource(booleans = {true, false})
    void aBookingOfASlotBeingCancelledWaitsForTheCancellation(boolean cancellationCommits) throws Exception {
        TestUser owner = testUsers.student();
        long seat = seat("M1");
        long id = api.booked(owner, seat, ten, noon);
        try (HeldTransaction cancellation = HeldTransaction.begin(postgres)) {
            Instant now = fixture.clock().instant().truncatedTo(ChronoUnit.MICROS);
            cancellation.execute("""
                    UPDATE reservation SET status = 'CANCELLED', cancelled_at = ?, cancelled_by = user_id,
                                           updated_at = ?, version = version + 1
                    WHERE id = ?
                    """, utc(now), utc(now), id);
            CompletableFuture<Reply> booking = inBackground(() -> api.book(testUsers.student(), seat, ten, noon));
            LockWaits.awaitBlocked(jdbc, 1, "insert into reservation");
            if (cancellationCommits) {
                cancellation.commit();
                booking.get(30, TimeUnit.SECONDS).expect(201);
            } else {
                cancellation.rollback();
                booking.get(30, TimeUnit.SECONDS).problem(409, "SEAT_ALREADY_RESERVED");
            }
        }
        assertThat(fixture.activeReservationsOnSeat(seat)).isOne();
    }

    /**
     * Optimistic locking: an administrator's cancellation, not committed yet, and the owner's. The
     * owner's version-checked {@code UPDATE} waits for the row; when the other commits, it matches no
     * row, and the owner gets 409. Only the first cancellation is recorded.
     */
    @Test
    void aCancellationThatLosesTheRaceForTheRowIsRefusedByTheVersion() throws Exception {
        TestUser owner = testUsers.student();
        TestUser admin = testUsers.admin();
        long id = api.booked(owner, seat("M1"), ten, noon);
        try (HeldTransaction adminCancellation = HeldTransaction.begin(postgres)) {
            Instant now = fixture.clock().instant().truncatedTo(ChronoUnit.MICROS);
            adminCancellation.execute("""
                    UPDATE reservation SET status = 'CANCELLED', cancelled_at = ?, cancelled_by = ?, updated_at = ?,
                                           version = version + 1
                    WHERE id = ? AND version = 0
                    """, utc(now), admin.id(), utc(now), id);
            CompletableFuture<Reply> ownerCancellation = inBackground(() -> api.cancel(owner, id));
            LockWaits.awaitBlocked(jdbc, 1, "update reservation");
            adminCancellation.commit();

            ownerCancellation.get(30, TimeUnit.SECONDS).problem(409, "OPTIMISTIC_LOCK_CONFLICT");
        }
        assertThat(fixture.row(id)).containsEntry("status", "CANCELLED").containsEntry("cancelled_by", admin.id())
                .containsEntry("version", 1L);
    }

    @AfterEach
    void stopBackgroundThreads() {
        background.shutdownNow();
    }

    // ---- Helpers ----

    private <T> CompletableFuture<T> inBackground(Supplier<T> task) {
        return CompletableFuture.supplyAsync(task, background);
    }

    private long seat(String label) {
        return catalog.seat(MAIN, label);
    }

    /**
     * Locks the {@code reservation} table against everyone: a request stops at its first statement
     * that reads reservations, still holding every row lock it took before.
     */
    private HeldTransaction lockReservationTable() {
        HeldTransaction gate = HeldTransaction.begin(postgres);
        gate.execute("LOCK TABLE reservation IN ACCESS EXCLUSIVE MODE");
        return gate;
    }

    /**
     * Sends every request from its own thread, all released at once by a latch once every thread is
     * waiting at it, and returns the replies in the order of the requests.
     */
    private List<Reply> race(List<Supplier<Reply>> requests) throws Exception {
        ExecutorService threads = Executors.newFixedThreadPool(requests.size());
        CountDownLatch ready = new CountDownLatch(requests.size());
        CountDownLatch go = new CountDownLatch(1);
        try {
            List<Future<Reply>> futures = new ArrayList<>();
            for (Supplier<Reply> request : requests) {
                futures.add(threads.submit(() -> {
                    ready.countDown();
                    go.await();
                    return request.get();
                }));
            }
            assertThat(ready.await(30, TimeUnit.SECONDS)).as("every request is at the start line").isTrue();
            long started = System.nanoTime();
            go.countDown();
            List<Reply> replies = new ArrayList<>();
            for (Future<Reply> future : futures) {
                replies.add(future.get(60, TimeUnit.SECONDS));
            }
            lastRace = Duration.ofNanos(System.nanoTime() - started);
            return replies;
        } finally {
            threads.shutdownNow();
        }
    }

    /** Logs how a race ended, by status and code, and how long it took on this machine. */
    private void report(String race, List<Reply> replies) {
        Map<String, Long> tally = replies.stream().collect(groupingBy(
                reply -> reply.status() + (reply.code() == null ? "" : " " + reply.code()), TreeMap::new, counting()));
        log.info("Race for {}: {} in {} ms", race, tally, lastRace.toMillis());
        assertThat(replies).as("no server error").noneMatch(reply -> reply.status() >= 500);
    }
}

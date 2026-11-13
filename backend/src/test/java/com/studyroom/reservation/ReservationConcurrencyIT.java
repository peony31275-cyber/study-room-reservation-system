package com.studyroom.reservation;

import static com.studyroom.support.PostgresError.DEADLOCK_DETECTED;
import static com.studyroom.support.PostgresError.EXCLUSION_VIOLATION;
import static com.studyroom.support.TestClockConfiguration.START;
import static java.util.stream.Collectors.counting;
import static java.util.stream.Collectors.groupingBy;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import com.studyroom.room.Seat;
import com.studyroom.support.MutableClock;
import com.studyroom.support.PostgresError;
import com.studyroom.support.PostgresJpaTest;
import com.studyroom.user.User;
import jakarta.persistence.EntityManager;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.stream.IntStream;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Competing, committed transactions against real PostgreSQL: the database's own guarantees, on
 * which the booking workflow will build. These are database-level tests. The booking API's own
 * concurrency suite, with HTTP requests and the booking rules, is a later step (Step 14).
 *
 * <ul>
 *   <li><strong>Staged races</strong> fix the interleaving. A transaction held open on its own JDBC
 *       connection writes first. The test waits, through {@code pg_stat_activity}, until the
 *       transaction under test is blocked behind it, then commits or rolls back. The outcome is the
 *       same on every run.</li>
 *   <li><strong>Free races</strong> release {@value #CONTENDERS} transactions at once, each already
 *       inside its transaction and holding its connection when the latch opens. Whatever the
 *       interleaving, the result must hold: no overlap committed, and every refusal comes from
 *       PostgreSQL. A loser is refused with {@code 23P01} (the exclusion constraint) or, when two
 *       inserts check each other's uncommitted row at the same moment, {@code 40P01} (PostgreSQL's
 *       deadlock detector picked it). Each free race logs how its losers were refused.</li>
 * </ul>
 *
 * <p>Every test commits, so the test-managed transaction is switched off, and each test deletes what
 * it created: rooms whose code starts with {@code RACE-}, accounts whose email starts with
 * {@code race-}, and their reservations. The shared container stays clean for the rolled-back tests.
 */
@PostgresJpaTest
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@Timeout(60)
class ReservationConcurrencyIT {

    private static final Logger log = LoggerFactory.getLogger(ReservationConcurrencyIT.class);

    /** Fewer than the pool's 20 connections, so that the race is decided by PostgreSQL, not by the pool. */
    private static final int CONTENDERS = 8;
    private static final AtomicInteger SEQUENCE = new AtomicInteger();

    private static final Instant TEN = Instant.parse("2026-11-20T10:00:00Z");
    private static final Instant ELEVEN = Instant.parse("2026-11-20T11:00:00Z");
    private static final Instant NOON = Instant.parse("2026-11-20T12:00:00Z");
    private static final Instant ONE = Instant.parse("2026-11-20T13:00:00Z");

    private static final String ACTIVE_OVERLAPS_ON_SEAT = """
            SELECT count(*) FROM reservation
            WHERE seat_id = ? AND status IN ('CONFIRMED', 'CHECKED_IN')
              AND tstzrange(start_time, end_time, '[)') && tstzrange(?, ?, '[)')
            """;

    @Autowired
    private ReservationRepository reservations;

    @Autowired
    private EntityManager entityManager;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Autowired
    private DataSource dataSource;

    @Autowired
    private MutableClock clock;

    private TransactionTemplate transaction;
    private TransactionTemplate concurrentTransaction;
    private JdbcTemplate jdbc;
    private List<Long> students;
    private List<Long> seats;
    private Duration lastRaceDuration = Duration.ZERO;

    @BeforeEach
    void createCommittedStudentsAndSeats() {
        clock.setInstant(START);
        transaction = new TransactionTemplate(transactionManager);
        concurrentTransaction = new TransactionTemplate(transactionManager);
        concurrentTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        jdbc = new JdbcTemplate(dataSource);
        int run = SEQUENCE.incrementAndGet();
        long roomId = jdbc.queryForObject("""
                INSERT INTO room (code, name, floor, room_type, opens_at, closes_at, created_at, updated_at)
                VALUES ('RACE-' || ?, 'Race Room', 1, 'GROUP', TIME '08:00', TIME '22:00', now(), now())
                RETURNING id
                """, Long.class, run);
        seats = jdbc.queryForList("""
                INSERT INTO seat (room_id, label, created_at, updated_at)
                SELECT ?, 'S' || g, now(), now() FROM generate_series(1, ?) AS g
                ORDER BY g
                RETURNING id
                """, Long.class, roomId, CONTENDERS);
        students = jdbc.queryForList("""
                INSERT INTO app_user (email, password_hash, full_name, role, created_at, updated_at)
                SELECT 'race-' || ? || '-' || g || '@example.com', 'not-a-real-hash', 'Racer ' || g, 'STUDENT', now(), now()
                FROM generate_series(1, ?) AS g
                ORDER BY g
                RETURNING id
                """, Long.class, run, CONTENDERS);
    }

    @AfterEach
    void deleteCommittedRows() {
        jdbc.update("""
                DELETE FROM reservation
                WHERE user_id IN (SELECT id FROM app_user WHERE email LIKE 'race-%')
                   OR seat_id IN (SELECT s.id FROM seat s JOIN room r ON r.id = s.room_id WHERE r.code LIKE 'RACE-%')
                """);
        jdbc.update("DELETE FROM seat WHERE room_id IN (SELECT id FROM room WHERE code LIKE 'RACE-%')");
        jdbc.update("DELETE FROM room WHERE code LIKE 'RACE-%'");
        jdbc.update("DELETE FROM app_user WHERE email LIKE 'race-%'");
    }

    // ---- Staged: an uncommitted conflicting row makes the second writer wait ----

    @Test
    void aConflictingInsertWaitsForTheTransactionAheadOfItAndIsRefusedWhenThatOneCommits() throws Exception {
        ExecutorService thread = Executors.newSingleThreadExecutor();
        try (Connection first = holdUncommittedReservation(student(0), seat(0), TEN, NOON)) {
            Future<Outcome> second = thread.submit(() -> reserve(student(1), seat(0), ELEVEN, ONE));

            awaitBlocked(1, "insert into reservation");
            assertThat(second).as("waiting for the first transaction, not refused or let through").isNotDone();
            first.commit();

            assertThat(second.get(30, TimeUnit.SECONDS).refusedWith()).isEqualTo("23P01 reservation_seat_no_overlap");
        } finally {
            thread.shutdownNow();
        }
        assertThat(activeStudentsOn(seat(0))).containsExactly(student(0));
    }

    @Test
    void aConflictingInsertWaitsForTheTransactionAheadOfItAndGoesThroughWhenThatOneRollsBack() throws Exception {
        ExecutorService thread = Executors.newSingleThreadExecutor();
        try (Connection first = holdUncommittedReservation(student(0), seat(0), TEN, NOON)) {
            Future<Outcome> second = thread.submit(() -> reserve(student(1), seat(0), ELEVEN, ONE));

            awaitBlocked(1, "insert into reservation");
            assertThat(second).isNotDone();
            first.rollback();

            assertThat(second.get(30, TimeUnit.SECONDS).committed()).isTrue();
        } finally {
            thread.shutdownNow();
        }
        assertThat(activeStudentsOn(seat(0))).containsExactly(student(1));
    }

    /**
     * Why {@code @Transactional} alone can't prevent a double booking. Both transactions check, in
     * their own transaction, that the seat is free, and both checks agree: at READ COMMITTED neither
     * sees the other's uncommitted row. A service that decides on that check would go ahead twice.
     * Only the exclusion constraint, which does see uncommitted rows, stops the second insert.
     */
    @Test
    void aCheckBeforeTheInsertFindsTheSeatFreeInBothTransactionsAndOnlyTheConstraintPreventsTheDoubleBooking()
            throws Exception {
        ExecutorService thread = Executors.newSingleThreadExecutor();
        try (Connection first = dataSource.getConnection()) {
            first.setAutoCommit(false);
            assertThat(activeOverlapsOnSeat(first, seat(0), TEN, NOON)).as("the first transaction's check").isZero();
            insertReservation(first, student(0), seat(0), TEN, NOON);

            Future<CheckedInsert> second = thread.submit(() -> checkThenReserve(student(1), seat(0), TEN, NOON));
            awaitBlocked(1, "insert into reservation");
            first.commit();

            CheckedInsert result = second.get(30, TimeUnit.SECONDS);
            assertThat(result.overlapsFound()).as("the second transaction's check found the seat free too").isZero();
            assertThat(result.outcome().refusedWith()).isEqualTo("23P01 reservation_seat_no_overlap");
        } finally {
            thread.shutdownNow();
        }
        assertThat(activeStudentsOn(seat(0))).containsExactly(student(0));
    }

    /**
     * A cancellation leaves the reservation's old row in the constraint's index until it commits. A
     * booking of the same slot meanwhile waits for it: it goes through if the cancellation commits,
     * and is refused if the cancellation rolls back. It's never let through early.
     */
    @ParameterizedTest(name = "the cancellation commits: {0}")
    @ValueSource(booleans = {true, false})
    void aBookingRacingACancellationOfTheSameSlotWaitsForTheCancellationsOutcome(boolean cancellationCommits)
            throws Exception {
        long existing = reserve(student(0), seat(0), TEN, NOON).id();
        ExecutorService thread = Executors.newSingleThreadExecutor();
        try (Connection canceller = dataSource.getConnection()) {
            canceller.setAutoCommit(false);
            try (PreparedStatement cancel = canceller.prepareStatement("""
                    UPDATE reservation
                    SET status = 'CANCELLED', cancelled_at = now(), cancelled_by = user_id, updated_at = now(),
                        version = version + 1
                    WHERE id = ?
                    """)) {
                cancel.setLong(1, existing);
                assertThat(cancel.executeUpdate()).isEqualTo(1);
            }
            Future<Outcome> booking = thread.submit(() -> reserve(student(1), seat(0), TEN, NOON));

            awaitBlocked(1, "insert into reservation");
            assertThat(booking).isNotDone();
            if (cancellationCommits) {
                canceller.commit();
            } else {
                canceller.rollback();
            }

            Outcome outcome = booking.get(30, TimeUnit.SECONDS);
            if (cancellationCommits) {
                assertThat(outcome.committed()).isTrue();
            } else {
                assertThat(outcome.refusedWith()).isEqualTo("23P01 reservation_seat_no_overlap");
            }
        } finally {
            thread.shutdownNow();
        }
        assertThat(activeStudentsOn(seat(0))).containsExactly(cancellationCommits ? student(1) : student(0));
    }

    // ---- Free races ----

    @Test
    void transactionsRacingForOneSeatAndSlotCommitExactlyOne() throws Exception {
        List<Request> requests = IntStream.range(0, CONTENDERS)
                .mapToObj(i -> new Request(student(i), seat(0), TEN, NOON))
                .toList();

        List<Outcome> outcomes = race(requests);

        report("one seat and slot", outcomes);
        List<Outcome> committed = outcomes.stream().filter(Outcome::committed).toList();
        assertThat(committed).hasSize(1);
        assertThat(outcomes).filteredOn(outcome -> !outcome.committed())
                .hasSize(CONTENDERS - 1)
                .allSatisfy(outcome -> assertRefusedBy(outcome, "reservation_seat_no_overlap"));
        assertThat(jdbc.queryForList(
                        "SELECT id FROM reservation WHERE seat_id = ? AND status IN ('CONFIRMED', 'CHECKED_IN')",
                        Long.class, seat(0)))
                .containsExactly(committed.getFirst().id());
    }

    @Test
    void oneStudentsTransactionsRacingForDifferentSeatsAtTheSameTimeCommitExactlyOne() throws Exception {
        List<Request> requests = IntStream.range(0, CONTENDERS)
                .mapToObj(i -> new Request(student(0), seat(i), TEN, NOON))
                .toList();

        List<Outcome> outcomes = race(requests);

        report("one student on every seat", outcomes);
        assertThat(outcomes).filteredOn(Outcome::committed).hasSize(1);
        assertThat(outcomes).filteredOn(outcome -> !outcome.committed())
                .hasSize(CONTENDERS - 1)
                .allSatisfy(outcome -> assertRefusedBy(outcome, "reservation_user_no_overlap"));
        assertThat(jdbc.queryForObject(
                        "SELECT count(*) FROM reservation WHERE user_id = ? AND status IN ('CONFIRMED', 'CHECKED_IN')",
                        Integer.class, student(0)))
                .isEqualTo(1);
    }

    @Test
    void transactionsRacingForStaggeredOverlappingSlotsNeverCommitAnOverlap() throws Exception {
        // Contender i wants one hour from 10:00 + 20i minutes: each overlaps up to two neighbours on
        // either side. Which ones win depends on the interleaving; the guarantees don't.
        List<Request> requests = IntStream.range(0, CONTENDERS)
                .mapToObj(i -> new Request(student(i), seat(0), TEN.plus(Duration.ofMinutes(20L * i)),
                        TEN.plus(Duration.ofMinutes(20L * i + 60))))
                .toList();

        List<Outcome> outcomes = race(requests);

        report("staggered slots on one seat", outcomes);
        List<Request> winners = IntStream.range(0, CONTENDERS).filter(i -> outcomes.get(i).committed())
                .mapToObj(requests::get).toList();
        assertThat(winners).isNotEmpty();
        assertThat(jdbc.queryForObject("""
                        SELECT count(*) FROM reservation a JOIN reservation b
                          ON a.id < b.id AND a.seat_id = b.seat_id
                         AND tstzrange(a.start_time, a.end_time, '[)') && tstzrange(b.start_time, b.end_time, '[)')
                        WHERE a.seat_id = ? AND a.status IN ('CONFIRMED', 'CHECKED_IN') AND b.status IN ('CONFIRMED', 'CHECKED_IN')
                        """, Integer.class, seat(0)))
                .as("overlapping pairs among the committed reservations")
                .isZero();
        for (int i = 0; i < CONTENDERS; i++) {
            Outcome outcome = outcomes.get(i);
            if (outcome.committed()) {
                continue;
            }
            assertRefusedBy(outcome, "reservation_seat_no_overlap");
            if (outcome.refusal().sqlState().equals(EXCLUSION_VIOLATION)) {
                Request refused = requests.get(i);
                assertThat(winners).as("an exclusion violation means a committed reservation overlaps request %d", i)
                        .anyMatch(winner -> winner.overlaps(refused));
            }
        }
    }

    // ---- Free races with the contested row locked first ----

    /**
     * The one-seat race again, with each transaction locking the seat's row first
     * ({@code FOR NO KEY UPDATE}), as the booking workflow is planned to (docs/architecture.md,
     * section 7.3). The contenders then insert one after another: each one after the winner sees
     * the winner's committed row, and the exclusion constraint refuses it at once. Without the lock
     * they insert together and wait for each other, and PostgreSQL's deadlock detector settles it
     * instead. The lock changes how a loser is refused, not whether: the constraint still decides.
     */
    @Test
    void withTheSeatsRowLockedFirstEveryLoserIsRefusedByTheSeatConstraint() throws Exception {
        List<Request> requests = IntStream.range(0, CONTENDERS)
                .mapToObj(i -> new Request(student(i), seat(0), TEN, NOON))
                .toList();

        List<Outcome> outcomes = race(requests, request -> lockRow("seat", request.seatId()));

        report("one seat and slot, seat row locked first", outcomes);
        assertThat(outcomes).filteredOn(Outcome::committed).hasSize(1);
        assertThat(outcomes).filteredOn(outcome -> !outcome.committed())
                .hasSize(CONTENDERS - 1)
                .allSatisfy(outcome -> assertThat(outcome.refusedWith()).isEqualTo("23P01 reservation_seat_no_overlap"));
    }

    @Test
    void withTheStudentsRowLockedFirstEveryLoserIsRefusedByTheStudentConstraint() throws Exception {
        List<Request> requests = IntStream.range(0, CONTENDERS)
                .mapToObj(i -> new Request(student(0), seat(i), TEN, NOON))
                .toList();

        List<Outcome> outcomes = race(requests, request -> lockRow("app_user", request.studentId()));

        report("one student on every seat, student row locked first", outcomes);
        assertThat(outcomes).filteredOn(Outcome::committed).hasSize(1);
        assertThat(outcomes).filteredOn(outcome -> !outcome.committed())
                .hasSize(CONTENDERS - 1)
                .allSatisfy(outcome -> assertThat(outcome.refusedWith()).isEqualTo("23P01 reservation_user_no_overlap"));
    }

    // ---- Optimistic locking: status changes can't overwrite each other ----

    @Test
    void aStatusChangeFromAStaleCopyIsRefusedAndTheNewerChangeSurvives() {
        long id = reserve(student(0), seat(0), TEN, NOON).id();

        Throwable thrown = catchThrowable(() -> transaction.executeWithoutResult(status -> {
            Reservation readByA = reservations.findById(id).orElseThrow();              // A reads version 0

            concurrentTransaction.executeWithoutResult(inner ->                          // B checks in: version 1
                    reservations.findById(id).orElseThrow().checkIn(clock.instant()));

            readByA.cancel(entityManager.getReference(User.class, student(0)), "too late", clock.instant());
            reservations.flush();                                                        // UPDATE ... WHERE version = 0
        }));

        assertThat(thrown).isInstanceOf(ObjectOptimisticLockingFailureException.class);
        assertThat(rowState(id)).as("B's committed change survived; A's stale one didn't")
                .isEqualTo("CHECKED_IN version=1 cancelled_at=null");
    }

    @Test
    void aStaleDetachedCopyCannotBeSavedOverNewerData() {
        long id = reserve(student(0), seat(0), TEN, NOON).id();
        Reservation clientCopy = transaction.execute(status -> reservations.findById(id).orElseThrow());
        transaction.executeWithoutResult(status -> reservations.findById(id).orElseThrow().markNoShow());

        clientCopy.checkIn(clock.instant());     // the stale copy still says CONFIRMED, so Java allows it
        Throwable thrown = catchThrowable(() -> transaction.executeWithoutResult(status -> reservations.save(clientCopy)));

        assertThat(thrown).isInstanceOf(ObjectOptimisticLockingFailureException.class);
        assertThat(rowState(id)).isEqualTo("NO_SHOW version=1 cancelled_at=null");
    }

    /**
     * The race the lifecycle job (Step 15) will run into: it marks a reservation as a no-show while
     * its owner checks in. A row lock held by the test lets both transactions read version 0 and
     * reach their {@code UPDATE} before either commits; once it's released, one wins and the other's
     * {@code UPDATE ... WHERE version = 0} matches no row.
     */
    @Test
    void aCheckInAndANoShowRacingForOneReservationCannotBothWin() throws Exception {
        long id = reserve(student(0), seat(0), TEN, NOON).id();
        ExecutorService threads = Executors.newFixedThreadPool(2);
        Future<Throwable> checkIn;
        Future<Throwable> noShow;
        try (Connection lockHolder = dataSource.getConnection()) {
            lockHolder.setAutoCommit(false);
            try (PreparedStatement lock = lockHolder.prepareStatement("SELECT id FROM reservation WHERE id = ? FOR UPDATE")) {
                lock.setLong(1, id);
                lock.executeQuery().close();
            }
            checkIn = threads.submit(() -> change(id, reservation -> reservation.checkIn(clock.instant())));
            noShow = threads.submit(() -> change(id, Reservation::markNoShow));

            awaitBlocked(2, "update reservation");
            lockHolder.commit();

            Throwable checkInFailure = checkIn.get(30, TimeUnit.SECONDS);
            Throwable noShowFailure = noShow.get(30, TimeUnit.SECONDS);
            assertThat(checkInFailure == null).as("exactly one of them commits").isNotEqualTo(noShowFailure == null);
            String winner = checkInFailure == null ? "CHECKED_IN" : "NO_SHOW";
            assertThat(checkInFailure == null ? noShowFailure : checkInFailure)
                    .isInstanceOf(ObjectOptimisticLockingFailureException.class);
            assertThat(rowState(id)).isEqualTo(winner + " version=1 cancelled_at=null");
        } finally {
            threads.shutdownNow();
        }
    }

    // ---- Helpers ----

    private long student(int index) {
        return students.get(index);
    }

    private long seat(int index) {
        return seats.get(index);
    }

    /** One transaction that tries to reserve: committed, or refused by PostgreSQL. */
    private Outcome reserve(long studentId, long seatId, Instant start, Instant end) {
        try {
            return Outcome.committed(transaction.execute(
                    status -> reservations.save(newReservation(studentId, seatId, start, end)).getId()));
        } catch (DataAccessException refused) {
            return Outcome.refused(PostgresError.of(refused));
        }
    }

    /**
     * What a {@code @Transactional} service that checks first would do: look for an overlap, and
     * reserve only if it finds none, all in one transaction.
     */
    private CheckedInsert checkThenReserve(long studentId, long seatId, Instant start, Instant end) {
        int[] found = new int[1];
        try {
            Long id = transaction.execute(status -> {
                found[0] = reservations.findActiveOnSeatOverlapping(seatId, start, end).size();
                if (found[0] > 0) {
                    return null;    // the check would have refused; it never does here
                }
                return reservations.save(newReservation(studentId, seatId, start, end)).getId();
            });
            return new CheckedInsert(found[0], Outcome.committed(id));
        } catch (DataAccessException refused) {
            return new CheckedInsert(found[0], Outcome.refused(PostgresError.of(refused)));
        }
    }

    /** References only: no SQL runs until the reservation is saved. */
    private Reservation newReservation(long studentId, long seatId, Instant start, Instant end) {
        return new Reservation(entityManager.getReference(User.class, studentId),
                entityManager.getReference(Seat.class, seatId), start, end);
    }

    private List<Outcome> race(List<Request> requests) throws Exception {
        return race(requests, request -> { });
    }

    /**
     * Every request in its own transaction on its own thread. Each one begins its transaction, which
     * takes its connection, then waits at the start line. The moment it opens, each runs
     * {@code beforeInsert} and inserts.
     */
    private List<Outcome> race(List<Request> requests, Consumer<Request> beforeInsert) throws Exception {
        ExecutorService threads = Executors.newFixedThreadPool(requests.size());
        CountDownLatch ready = new CountDownLatch(requests.size());
        CountDownLatch go = new CountDownLatch(1);
        try {
            List<Future<Outcome>> futures = new ArrayList<>();
            for (Request request : requests) {
                futures.add(threads.submit(() -> {
                    try {
                        return Outcome.committed(transaction.execute(status -> {
                            Reservation reservation = newReservation(request.studentId(), request.seatId(),
                                    request.start(), request.end());
                            ready.countDown();
                            awaitUninterruptibly(go);
                            beforeInsert.accept(request);
                            return reservations.save(reservation).getId();
                        }));
                    } catch (DataAccessException refused) {
                        return Outcome.refused(PostgresError.of(refused));
                    }
                }));
            }
            assertThat(ready.await(30, TimeUnit.SECONDS)).as("every contender is in its transaction").isTrue();
            long started = System.nanoTime();
            go.countDown();
            List<Outcome> outcomes = new ArrayList<>();
            for (Future<Outcome> future : futures) {
                outcomes.add(future.get(45, TimeUnit.SECONDS));
            }
            lastRaceDuration = Duration.ofNanos(System.nanoTime() - started);
            return outcomes;
        } finally {
            threads.shutdownNow();
        }
    }

    /** Locks the row in the calling thread's transaction, as a booking would before inserting. */
    private void lockRow(String table, long id) {
        jdbc.queryForObject("SELECT id FROM " + table + " WHERE id = ? FOR NO KEY UPDATE", Long.class, id);
    }

    /** Reads the reservation, changes it and commits; returns {@code null}, or what made it fail. */
    private Throwable change(long id, Consumer<Reservation> change) {
        try {
            transaction.executeWithoutResult(status -> {
                change.accept(reservations.findById(id).orElseThrow());
                reservations.flush();
            });
            return null;
        } catch (RuntimeException failure) {
            return failure;
        }
    }

    /** A transaction on its own connection with a confirmed reservation inserted and not committed. */
    private Connection holdUncommittedReservation(long studentId, long seatId, Instant start, Instant end)
            throws SQLException {
        Connection connection = dataSource.getConnection();
        connection.setAutoCommit(false);
        insertReservation(connection, studentId, seatId, start, end);
        return connection;
    }

    private static void insertReservation(Connection connection, long studentId, long seatId, Instant start, Instant end)
            throws SQLException {
        try (PreparedStatement insert = connection.prepareStatement("""
                INSERT INTO reservation (user_id, seat_id, start_time, end_time, status, created_at, updated_at)
                VALUES (?, ?, ?, ?, 'CONFIRMED', now(), now())
                """)) {
            insert.setLong(1, studentId);
            insert.setLong(2, seatId);
            insert.setObject(3, start.atOffset(ZoneOffset.UTC));
            insert.setObject(4, end.atOffset(ZoneOffset.UTC));
            insert.executeUpdate();
        }
    }

    private static int activeOverlapsOnSeat(Connection connection, long seatId, Instant from, Instant to)
            throws SQLException {
        try (PreparedStatement query = connection.prepareStatement(ACTIVE_OVERLAPS_ON_SEAT)) {
            query.setLong(1, seatId);
            query.setObject(2, from.atOffset(ZoneOffset.UTC));
            query.setObject(3, to.atOffset(ZoneOffset.UTC));
            try (ResultSet result = query.executeQuery()) {
                result.next();
                return result.getInt(1);
            }
        }
    }

    /** Waits until this many sessions of this database wait for a lock while running such a statement. */
    private void awaitBlocked(int count, String statementStart) throws InterruptedException {
        Instant deadline = Instant.now().plus(Duration.ofSeconds(15));
        while (Instant.now().isBefore(deadline)) {
            Integer waiting = jdbc.queryForObject("""
                    SELECT count(*) FROM pg_stat_activity
                    WHERE datname = current_database() AND wait_event_type = 'Lock' AND query ILIKE ? || '%'
                    """, Integer.class, statementStart);
            if (waiting != null && waiting >= count) {
                return;
            }
            Thread.sleep(20);
        }
        throw new AssertionError("Fewer than " + count + " sessions ever waited on a lock in: " + statementStart);
    }

    private List<Long> activeStudentsOn(long seatId) {
        return jdbc.queryForList("SELECT user_id FROM reservation WHERE seat_id = ? AND status IN ('CONFIRMED', 'CHECKED_IN')",
                Long.class, seatId);
    }

    private String rowState(long id) {
        return jdbc.queryForObject("SELECT status || ' version=' || version || ' cancelled_at=' || coalesce(cancelled_at::text, 'null') "
                + "FROM reservation WHERE id = ?", String.class, id);
    }

    /** A loser must have been refused by PostgreSQL: by this constraint, or by the deadlock detector. */
    private static void assertRefusedBy(Outcome outcome, String constraint) {
        assertThat(outcome.refusal().sqlState()).isIn(EXCLUSION_VIOLATION, DEADLOCK_DETECTED);
        if (outcome.refusal().sqlState().equals(EXCLUSION_VIOLATION)) {
            assertThat(outcome.refusal().constraint()).isEqualTo(constraint);
        }
    }

    /** Logs how a free race ended, and how long it took on this machine, from the start line to the last outcome. */
    private void report(String race, List<Outcome> outcomes) {
        Map<String, Long> tally = outcomes.stream()
                .collect(groupingBy(outcome -> outcome.committed() ? "committed" : outcome.refusedWith(), TreeMap::new, counting()));
        log.info("Race for {}, {} transactions: {} in {} ms", race, outcomes.size(), tally, lastRaceDuration.toMillis());
    }

    private static void awaitUninterruptibly(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted at the start line", interrupted);
        }
    }

    private record Request(long studentId, long seatId, Instant start, Instant end) {

        /** Half-open intervals: sharing only an endpoint isn't an overlap. */
        boolean overlaps(Request other) {
            return seatId == other.seatId && start.isBefore(other.end) && other.start.isBefore(end);
        }
    }

    /** What became of one transaction: committed, with its reservation's id, or refused by PostgreSQL. */
    private record Outcome(Long id, PostgresError refusal) {

        static Outcome committed(Long id) {
            return new Outcome(id, null);
        }

        static Outcome refused(PostgresError refusal) {
            return new Outcome(null, refusal);
        }

        boolean committed() {
            return id != null;
        }

        /** "23P01 reservation_seat_no_overlap", or "40P01" for a deadlock, which names no constraint. */
        String refusedWith() {
            if (refusal == null) {
                return "not refused: committed as " + id;
            }
            return refusal.constraint() == null ? refusal.sqlState() : refusal.sqlState() + " " + refusal.constraint();
        }
    }

    private record CheckedInsert(int overlapsFound, Outcome outcome) {
    }
}

package com.studyroom.reservation;

import static com.studyroom.support.BookingFixture.MAIN;
import static com.studyroom.support.BookingFixture.SPARE;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;

import com.studyroom.reservation.ReservationLifecycle.Outcome;
import com.studyroom.reservation.ReservationLifecycle.Result;
import com.studyroom.reservation.ReservationLifecycle.Transition;
import com.studyroom.security.TokenService;
import com.studyroom.support.ApiClient.Reply;
import com.studyroom.support.BookingApi;
import com.studyroom.support.BookingApiTest;
import com.studyroom.support.BookingFixture;
import com.studyroom.support.BookingFixture.Catalog;
import com.studyroom.support.HeldTransaction;
import com.studyroom.support.LockWaits;
import com.studyroom.support.Race;
import com.studyroom.support.ReservationInvariants;
import com.studyroom.user.TestUsers;
import com.studyroom.user.TestUsers.TestUser;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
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
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * The lifecycle job racing check-ins, cancellations and other instances of itself, on PostgreSQL,
 * with committed transactions. Each race is staged first: a transaction of the test's own
 * ({@link HeldTransaction}) holds the reservation, as another instance's batch, a check-in or any
 * other writer in progress would, and the test waits, through {@code pg_stat_activity}
 * ({@link LockWaits}), until the request under test is blocked exactly there; no sleeps. Then rounds
 * of free races, released together by a latch, whose outcome may differ from run to run but must
 * always be one of the allowed ones.
 *
 * <p>Whatever the order: no reservation changes twice, none takes a change the lifecycle doesn't
 * allow, no update is lost (every version is exactly one more per change), and the loser of a
 * race gets a 409 that says why, never a 500. The job never waits for a lock: a run that meets a
 * held row passes over it and reports it as skipped.
 */
@BookingApiTest
@Timeout(value = 2, unit = TimeUnit.MINUTES)
class LifecycleConcurrencyIT {

    private static final Logger log = LoggerFactory.getLogger(LifecycleConcurrencyIT.class);
    private static final int ROUNDS = 8;

    @LocalServerPort
    private int port;

    @Autowired
    private BookingFixture fixture;

    @Autowired
    private TestUsers testUsers;

    @Autowired
    private TokenService tokens;

    @Autowired
    private ReservationLifecycle lifecycle;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private NamedParameterJdbcTemplate namedJdbc;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Autowired
    private ApplicationEventPublisher events;

    @Autowired
    private PostgreSQLContainer postgres;

    private ExecutorService threads;
    private BookingApi api;
    private Catalog catalog;
    private TestUser student;
    private Instant ten;
    private Instant noon;

    @BeforeEach
    void startFromTheCatalog() {
        catalog = fixture.reset();
        api = new BookingApi(port, tokens, fixture);
        student = testUsers.student();
        ten = fixture.at(1, "10:00");
        noon = fixture.at(1, "12:00");
        threads = Executors.newCachedThreadPool();
    }

    @AfterEach
    void stopThreads() {
        threads.shutdownNow();
    }

    // ---- A: a check-in against the job's no-show ----

    @Test
    void aCheckInThatReachesTheRowWhileTheJobHoldsItWaitsForTheJobAndLosesOnTheVersion() throws Exception {
        long id = api.booked(student, seat("M1"), ten, noon);
        Instant closes = ten.plus(Duration.ofMinutes(15));
        // The request's clock reads the window's last instant; the job's, on another instance, a microsecond later.
        fixture.clock().setInstant(closes);
        Instant jobInstant = closes.plusNanos(1_000);

        try (HeldTransaction job = HeldTransaction.begin(postgres)) {
            assertThat(heldBatch(job, Transition.NO_SHOW, jobInstant, 100)).isEqualTo(1);
            CompletableFuture<Reply> checkIn = async(() -> api.checkIn(student, id));
            LockWaits.awaitBlocked(jdbc, 1, "update reservation");
            job.commit();

            checkIn.get(30, SECONDS).problem(409, "OPTIMISTIC_LOCK_CONFLICT");
        }
        assertThat(fixture.row(id)).containsEntry("status", "NO_SHOW").containsEntry("version", 1L)
                .containsEntry("checked_in_at", null);
        // Asked again, the owner learns why.
        api.checkIn(student, id).problem(409, "INVALID_STATUS_TRANSITION");
        assertInvariants(jobInstant);
    }

    @Test
    void theJobPassesOverAReservationWhoseCheckInIsInProgressWithoutWaitingAndTheCheckInStands() {
        long id = api.booked(student, seat("M1"), ten, noon);
        Instant closes = ten.plus(Duration.ofMinutes(15));
        Instant jobInstant = closes.plusNanos(1_000);

        try (HeldTransaction checkIn = HeldTransaction.begin(postgres)) {
            assertThat(checkIn.execute("""
                    UPDATE reservation SET status = 'CHECKED_IN', checked_in_at = ?, updated_at = ?, version = version + 1
                    WHERE id = ? AND version = 0
                    """, utc(closes), utc(closes), id)).isEqualTo(1);

            // It returns while the row is still locked: the job never waits for a lock.
            Outcome passing = lifecycle.run(jobInstant);

            assertThat(passing.noShows()).isEqualTo(new Result(0, 1, 0, true));
            checkIn.commit();
        }
        assertThat(lifecycle.run(jobInstant).isQuiet()).as("a checked-in reservation isn't a no-show").isTrue();
        assertThat(fixture.row(id)).containsEntry("status", "CHECKED_IN").containsEntry("version", 1L);
    }

    @Test
    void aCheckInAtTheWindowsLastInstantAndTheJobAMicrosecondLaterNeverBothWin() throws Exception {
        // One reservation per round, back to back on one seat, so a round's run finds only its own due.
        List<Long> ids = new ArrayList<>();
        List<TestUser> owners = new ArrayList<>();
        List<Instant> closings = new ArrayList<>();
        Instant start = fixture.at(1, "08:00");
        for (int round = 0; round < ROUNDS; round++) {
            TestUser owner = testUsers.student();
            ids.add(api.booked(owner, seat("M1"), start, start.plus(Duration.ofMinutes(30))));
            owners.add(owner);
            closings.add(start.plus(Duration.ofMinutes(15)));
            start = start.plus(Duration.ofMinutes(30));
        }
        Map<String, Integer> outcomes = new TreeMap<>();

        for (int round = 0; round < ROUNDS; round++) {
            long id = ids.get(round);
            TestUser owner = owners.get(round);
            Instant closes = closings.get(round);
            fixture.clock().setInstant(closes);

            List<Object> results = together(() -> api.checkIn(owner, id), () -> lifecycle.run(closes.plusNanos(1_000)));

            Reply checkIn = (Reply) results.get(0);
            Outcome job = (Outcome) results.get(1);
            Map<String, Object> row = fixture.row(id);
            assertThat(row).as("round %d", round).containsEntry("version", 1L);
            if (checkIn.status() == 200) {
                assertThat(job.noShows().processed()).isZero();
                assertThat(row).containsEntry("status", "CHECKED_IN");
                outcomes.merge("checked in", 1, Integer::sum);
            } else {
                assertThat(checkIn.code()).as(checkIn.body()).isIn("OPTIMISTIC_LOCK_CONFLICT", "INVALID_STATUS_TRANSITION");
                assertThat(job.noShows().processed()).isEqualTo(1);
                assertThat(row).containsEntry("status", "NO_SHOW").containsEntry("checked_in_at", null);
                outcomes.merge("no-show, the check-in got " + checkIn.code(), 1, Integer::sum);
            }
        }
        log.info("A check-in against the job, {} rounds: {}", ROUNDS, outcomes);
        assertInvariants(closings.getLast().plusNanos(1_000));
    }

    // ---- B: two check-ins at once ----

    @Test
    void twoCheckInsHeldAtTheRowTogetherCommitOnceAndTheSecondLosesOnTheVersion() throws Exception {
        long id = api.booked(student, seat("M1"), ten, noon);
        fixture.clock().setInstant(ten);

        try (HeldTransaction gate = HeldTransaction.begin(postgres)) {
            gate.execute("SELECT id FROM reservation WHERE id = ? FOR UPDATE", id);
            CompletableFuture<Reply> first = async(() -> api.checkIn(student, id));
            CompletableFuture<Reply> second = async(() -> api.checkIn(student, id));
            LockWaits.awaitBlocked(jdbc, 2, "update reservation");
            gate.rollback();

            assertThat(tally(List.of(first.get(30, SECONDS), second.get(30, SECONDS))))
                    .isEqualTo(Map.of("200", 1L, "409 OPTIMISTIC_LOCK_CONFLICT", 1L));
        }
        assertThat(fixture.row(id)).containsEntry("status", "CHECKED_IN").containsEntry("version", 1L);
        assertThat(BookingFixture.instant(fixture.row(id).get("checked_in_at"))).isEqualTo(ten);
    }

    @Test
    void eightCheckInsOfOneReservationAtOnceCommitExactlyOne() throws Exception {
        for (int round = 0; round < 5; round++) {
            TestUser owner = testUsers.student();
            long id = api.booked(owner, seat("M" + (round + 1)), ten, noon);
            fixture.clock().setInstant(ten);

            Race.Result race = Race.run(Collections.<Supplier<Reply>>nCopies(8, () -> api.checkIn(owner, id)));

            assertThat(race.withStatus(200)).as(race.describe()).hasSize(1);
            assertThat(race.except(200)).allSatisfy(reply -> assertThat(reply.code())
                    .isIn("OPTIMISTIC_LOCK_CONFLICT", "INVALID_STATUS_TRANSITION"));
            assertThat(fixture.row(id)).containsEntry("status", "CHECKED_IN").containsEntry("version", 1L);
            log.info("Eight check-ins of one reservation: {}", race.describe());
        }
    }

    // ---- C: instances of the job at once ----

    @Test
    void aSecondInstancePassesOverTheRowsAnotherInstancesBatchHoldsAndEveryRowChangesOnce() {
        List<Long> due = fixture.insertBackToBack(student.id(), catalog.seat(SPARE, "S1"), ten, Duration.ofMinutes(30), 10,
                "CONFIRMED");

        try (HeldTransaction first = HeldTransaction.begin(postgres)) {
            assertThat(heldBatch(first, Transition.NO_SHOW, ten, 4)).isEqualTo(4);

            Outcome second = lifecycle.run(ten);

            assertThat(second.noShows()).isEqualTo(new Result(6, 4, 0, true));
            first.commit();
        }
        assertThat(due).allSatisfy(id -> assertThat(fixture.row(id)).containsEntry("status", "NO_SHOW").containsEntry("version", 1L));
        assertThat(lifecycle.run(ten).isQuiet()).isTrue();
    }

    @Test
    void fourInstancesRunningAtOnceShareTheBacklogAndChangeEveryReservationExactlyOnce() throws Exception {
        TestUser attendee = testUsers.student();
        List<Long> confirmed = fixture.insertBackToBack(student.id(), catalog.seat(SPARE, "S1"), ten, Duration.ofMinutes(30), 150,
                "CONFIRMED");
        List<Long> checkedIn = fixture.insertBackToBack(attendee.id(), catalog.seat(SPARE, "S2"), ten, Duration.ofMinutes(30), 150,
                "CHECKED_IN");

        List<Object> runs = together(() -> withBatchSize(7).run(ten), () -> withBatchSize(7).run(ten),
                () -> withBatchSize(7).run(ten), () -> withBatchSize(7).run(ten));

        List<Outcome> outcomes = runs.stream().map(Outcome.class::cast).toList();
        assertThat(outcomes.stream().mapToInt(outcome -> outcome.noShows().processed()).sum()).isEqualTo(150);
        assertThat(outcomes.stream().mapToInt(outcome -> outcome.completions().processed()).sum()).isEqualTo(150);
        assertThat(outcomes).allSatisfy(outcome -> {
            assertThat(outcome.isComplete()).isTrue();
            assertThat(outcome.noShows().failed() + outcome.completions().failed()).isZero();
        });
        // Exactly once: one change each, so every version is 1.
        assertThat(jdbc.queryForObject("SELECT count(*) FROM reservation WHERE id = ANY (?) AND status = 'NO_SHOW' AND version = 1",
                Integer.class, (Object) confirmed.toArray(Long[]::new))).isEqualTo(150);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM reservation WHERE id = ANY (?) AND status = 'COMPLETED' AND version = 1",
                Integer.class, (Object) checkedIn.toArray(Long[]::new))).isEqualTo(150);
        log.info("Four instances on 300 due reservations: {}", outcomes.stream()
                .map(outcome -> outcome.noShows().processed() + "+" + outcome.completions().processed())
                .collect(Collectors.joining(", ")));
    }

    // ---- D: a completion while another transaction holds the reservation ----

    @Test
    void theJobPassesOverAnEndedCheckedInReservationAnotherTransactionHoldsAndCompletesItOnceReleased() {
        long id = api.booked(student, seat("M1"), ten, noon);
        fixture.clock().setInstant(ten);
        api.checkIn(student, id).expect(200);

        try (HeldTransaction other = HeldTransaction.begin(postgres)) {
            other.execute("SELECT id FROM reservation WHERE id = ? FOR UPDATE", id);

            assertThat(lifecycle.run(noon).completions()).isEqualTo(new Result(0, 1, 0, true));
            other.rollback();
        }
        assertThat(lifecycle.run(noon).completions()).isEqualTo(new Result(1, 0, 0, true));
        assertThat(fixture.row(id)).containsEntry("status", "COMPLETED").containsEntry("version", 2L);
    }

    @Test
    void aCompletionAnotherInstanceIsRecordingIsNeverRecordedTwice() {
        long id = api.booked(student, seat("M1"), ten, noon);
        fixture.clock().setInstant(ten);
        api.checkIn(student, id).expect(200);

        try (HeldTransaction first = HeldTransaction.begin(postgres)) {
            assertThat(heldBatch(first, Transition.COMPLETION, noon, 100)).isEqualTo(1);

            assertThat(lifecycle.run(noon).completions()).isEqualTo(new Result(0, 1, 0, true));
            first.commit();
        }
        assertThat(lifecycle.run(noon).isQuiet()).isTrue();
        assertThat(fixture.row(id)).containsEntry("status", "COMPLETED").as("changed once after the check-in")
                .containsEntry("version", 2L);
    }

    // ---- E: a cancellation against a check-in ----

    @Test
    void anAdministratorsCancellationAndTheOwnersCheckInHeldAtTheRowTogetherCommitExactlyOne() throws Exception {
        long id = api.booked(student, seat("M1"), ten, noon);
        fixture.clock().setInstant(ten);
        TestUser admin = testUsers.admin();

        try (HeldTransaction gate = HeldTransaction.begin(postgres)) {
            gate.execute("SELECT id FROM reservation WHERE id = ? FOR UPDATE", id);
            CompletableFuture<Reply> cancel = async(() -> api.adminCancel(admin, id, "Needed for an exam"));
            CompletableFuture<Reply> checkIn = async(() -> api.checkIn(student, id));
            LockWaits.awaitBlocked(jdbc, 2, "update reservation");
            gate.rollback();

            Reply cancelled = cancel.get(30, SECONDS);
            Reply checkedIn = checkIn.get(30, SECONDS);
            assertThat(List.of(cancelled.status(), checkedIn.status())).containsExactlyInAnyOrder(200, 409);
            (cancelled.status() == 409 ? cancelled : checkedIn).problem(409, "OPTIMISTIC_LOCK_CONFLICT");
            assertSettledByExactlyOne(id, cancelled.status() == 200, admin);
        }
    }

    @Test
    void anAdministratorsCancellationAndTheOwnersCheckInAtOnceNeverBothWin() throws Exception {
        TestUser admin = testUsers.admin();
        Map<String, Long> outcomes = new TreeMap<>();
        for (int round = 0; round < ROUNDS; round++) {
            TestUser owner = testUsers.student();
            long id = api.booked(owner, seat("M" + (round + 1)), ten, noon);
            fixture.clock().setInstant(ten);

            Race.Result race = Race.run(List.<Supplier<Reply>>of(() -> api.adminCancel(admin, id, null),
                    () -> api.checkIn(owner, id)));

            Reply cancelled = race.replies().get(0);
            Reply checkedIn = race.replies().get(1);
            assertThat(race.withStatus(200)).as(race.describe()).hasSize(1);
            Reply loser = cancelled.status() == 200 ? checkedIn : cancelled;
            assertThat(loser.code()).as(loser.body())
                    .isIn("OPTIMISTIC_LOCK_CONFLICT", "RESERVATION_NOT_CANCELLABLE", "INVALID_STATUS_TRANSITION");
            assertSettledByExactlyOne(id, cancelled.status() == 200, admin);
            outcomes.merge((cancelled.status() == 200 ? "cancelled, " : "checked in, ") + loser.code(), 1L, Long::sum);
        }
        log.info("An administrator's cancellation against a check-in, {} rounds: {}", ROUNDS, outcomes);
        assertInvariants(ten);
    }

    // ---- Helpers ----

    private long seat(String label) {
        return catalog.seat(MAIN, label);
    }

    /** Exactly one of the two changes is recorded, with the columns its status requires, and one version step. */
    private void assertSettledByExactlyOne(long id, boolean cancellationWon, TestUser admin) {
        Map<String, Object> row = fixture.row(id);
        assertThat(row).containsEntry("version", 1L);
        if (cancellationWon) {
            assertThat(row).containsEntry("status", "CANCELLED").containsEntry("cancelled_by", admin.id())
                    .containsEntry("checked_in_at", null);
        } else {
            assertThat(row).containsEntry("status", "CHECKED_IN").containsEntry("cancelled_at", null)
                    .containsEntry("cancelled_by", null);
        }
    }

    /**
     * Runs the job's batch statement in the held transaction, as another instance's batch that hasn't
     * committed yet: its rows stay locked until the test commits or rolls back.
     */
    private int heldBatch(HeldTransaction held, Transition transition, Instant now, int limit) {
        Instant cutoff = transition == Transition.NO_SHOW ? fixture.policy().noShowIfStartedBefore(now) : now;
        Map<String, Object> parameters = Map.of("cutoff", utc(cutoff), "now", utc(now), "excluded", new Long[0], "limit", limit);
        String sql = NamedParameterUtils.substituteNamedParameters(transition.settleBatch, new MapSqlParameterSource(parameters));
        return held.execute(sql, NamedParameterUtils.buildValueArray(transition.settleBatch, parameters));
    }

    private ReservationLifecycle withBatchSize(int batchSize) {
        return new ReservationLifecycle(namedJdbc, transactionManager, fixture.policy(),
                new LifecycleSettings(false, Duration.ofMinutes(1), batchSize), new SimpleMeterRegistry(), events);
    }

    private CompletableFuture<Reply> async(Supplier<Reply> request) {
        return CompletableFuture.supplyAsync(request, threads);
    }

    /** Runs the tasks at the same moment, each on a thread of its own, released by one latch; their results in order. */
    private List<Object> together(Supplier<?>... tasks) throws Exception {
        CountDownLatch ready = new CountDownLatch(tasks.length);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<?>> futures = new ArrayList<>();
        for (Supplier<?> task : tasks) {
            futures.add(threads.submit(() -> {
                ready.countDown();
                go.await();
                return task.get();
            }));
        }
        assertThat(ready.await(30, SECONDS)).as("every task is at the start line").isTrue();
        go.countDown();
        List<Object> results = new ArrayList<>();
        for (Future<?> future : futures) {
            results.add(future.get(60, SECONDS));
        }
        return results;
    }

    private static Map<String, Long> tally(List<Reply> replies) {
        return replies.stream().collect(Collectors.groupingBy(
                reply -> reply.status() + (reply.status() < 400 ? "" : " " + reply.code()), TreeMap::new, Collectors.counting()));
    }

    private void assertInvariants(Instant now) {
        new ReservationInvariants(jdbc, fixture.policy()).assertHold(now);
    }

    private static OffsetDateTime utc(Instant instant) {
        return instant.atOffset(ZoneOffset.UTC);
    }
}

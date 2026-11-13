package com.studyroom.reservation;

import static com.studyroom.support.BookingFixture.MAIN;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;

import com.studyroom.security.TokenService;
import com.studyroom.support.ApiClient.Reply;
import com.studyroom.support.BookingApi;
import com.studyroom.support.BookingApiTest;
import com.studyroom.support.BookingFixture;
import com.studyroom.support.BookingFixture.Catalog;
import com.studyroom.support.BookingFixture.ExtraRoom;
import com.studyroom.support.HeldTransaction;
import com.studyroom.support.LockWaits;
import com.studyroom.support.Race;
import com.studyroom.support.ReservationInvariants;
import com.studyroom.user.TestUsers;
import com.studyroom.user.TestUsers.TestUser;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Supplier;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * The booking API under bursts of 20, 50 and 100 requests released at once, over real HTTP against
 * PostgreSQL, with the application's own resources: 20 pooled connections, a 5-second wait for one,
 * a 2-second bound on lock waits. Every burst here stays within them, so every request is decided,
 * with a 201 or the right 409, never a 5xx. What happens beyond them is {@code ConstrainedResourcesIT}'s
 * subject; the first, smaller races are {@code BookingConcurrencyIT}'s.
 *
 * <p><strong>After every race the database is checked on its own terms</strong>
 * ({@link ReservationInvariants}): no two active reservations overlap on a seat or for a user, no
 * user is over the quota, nothing active sits on a retired seat, in an inactive room or outside its
 * room's opening hours. And the table holds exactly the reservations the 201s announced: a refused
 * request left nothing behind.
 *
 * <p><strong>Deadlocks and retries are counted, not assumed.</strong> The application counts every
 * transaction PostgreSQL aborts for a transient reason ({@code studyroom.transient.failures}); each
 * race asserts that the counter didn't move, and logs its tally and duration on this machine. That's
 * what these workloads did, not a promise for every workload: a writer that ignores the lock order
 * still deadlocks with a booking ({@code BookingConcurrencyIT}), and one test here stages exactly
 * that to show the retry runs in a new transaction.
 */
@BookingApiTest
@Timeout(300)
class HighConcurrencyBookingIT {

    private static final Logger log = LoggerFactory.getLogger(HighConcurrencyBookingIT.class);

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
    /** 100 seats, open 08:00 to 22:00. */
    private ExtraRoom large;
    private ReservationInvariants invariants;
    private Instant ten;
    private Instant noon;
    private double transientFailuresBefore;
    /** Threads of their own for requests that block, never the common pool. */
    private final ExecutorService background = Executors.newCachedThreadPool();

    @BeforeEach
    void startFromTheCatalogWithALargeRoom() {
        catalog = fixture.reset();
        large = fixture.addRoom("BK-LARGE", "08:00", "22:00", 100);
        api = new BookingApi(port, tokens, fixture);
        invariants = new ReservationInvariants(jdbc, policy);
        ten = fixture.at(1, "10:00");
        noon = fixture.at(1, "12:00");
        transientFailuresBefore = transientFailures();
    }

    @AfterEach
    void stopBackgroundThreads() {
        background.shutdownNow();
    }

    // ---- A. One seat, many students ----

    @ParameterizedTest(name = "{0} students")
    @ValueSource(ints = {20, 50, 100})
    void ofManyStudentsBookingOneSeatForOneSlotAtOnceExactlyOneGetsIt(int contenders) throws Exception {
        long seat = catalog.seat(MAIN, "M1");
        List<TestUser> students = students(contenders);

        Race.Result race = Race.run(students.stream()
                .<Supplier<Reply>>map(student -> () -> api.book(student, seat, ten, noon)).toList());

        report("one seat and slot, " + contenders + " students", race);
        assertThat(race.withStatus(201)).hasSize(1);
        assertThat(race.except(201)).hasSize(contenders - 1)
                .allSatisfy(reply -> reply.problem(409, "SEAT_ALREADY_RESERVED"));
        assertThat(reservationIds()).as("the one reservation announced, and nothing else")
                .containsExactlyInAnyOrderElementsOf(race.createdIds());
        assertDecidedWithoutTransientFailures();
    }

    // ---- B. One student, many bookings ----

    @Test
    void oneStudentsTwentyBookingsOfTwentySeatsForOneSlotAtOnceCommitExactlyOne() throws Exception {
        TestUser student = testUsers.student();

        Race.Result race = Race.run(large.seats().subList(0, 20).stream()
                .<Supplier<Reply>>map(seat -> () -> api.book(student, seat, ten, noon)).toList());

        report("one student, one slot, 20 seats", race);
        assertThat(race.withStatus(201)).hasSize(1);
        assertThat(race.except(201)).hasSize(19).allSatisfy(reply -> reply.problem(409, "OVERLAPPING_RESERVATION"));
        assertThat(reservationIds()).containsExactlyInAnyOrderElementsOf(race.createdIds());
        assertDecidedWithoutTransientFailures();
    }

    @Test
    void oneStudentsTwentyBookingsOfSeparateSlotsAtOnceStopAtTheQuota() throws Exception {
        TestUser student = testUsers.student();
        List<Supplier<Reply>> bookings = new ArrayList<>();
        // Twenty one-hour slots over five days, none overlapping another: only the quota can refuse.
        for (int day = 1; day <= 5; day++) {
            for (String start : List.of("08:00", "10:00", "12:00", "14:00")) {
                Instant from = fixture.at(day, start);
                long seat = large.seats().get(bookings.size());
                bookings.add(() -> api.book(student, seat, from, from.plus(Duration.ofHours(1))));
            }
        }

        Race.Result race = Race.run(bookings);

        report("one student, 20 separate slots", race);
        assertThat(race.withStatus(201)).hasSize(policy.maxActiveReservations());
        assertThat(race.except(201)).hasSize(20 - policy.maxActiveReservations())
                .allSatisfy(reply -> reply.problem(409, "RESERVATION_LIMIT_REACHED"));
        assertThat(reservationIds()).containsExactlyInAnyOrderElementsOf(race.createdIds());
        assertDecidedWithoutTransientFailures();
    }

    /**
     * Twenty two-hour bookings, starting every half hour from 08:00, so each overlaps the three before
     * and the three after it. Whatever order the student's row lock lets them through in, the ones
     * that succeed don't overlap each other, there are at most three, and each refusal has its reason:
     * an overlap with one that succeeded, or the quota, once three have.
     */
    @Test
    void oneStudentsOverlappingBookingsAtOnceNeverOverlapEachOtherNorExceedTheQuota() throws Exception {
        TestUser student = testUsers.student();
        List<Instant> starts = IntStream.range(0, 20)
                .mapToObj(k -> fixture.at(1, "08:00").plus(Duration.ofMinutes(30L * k))).toList();

        Race.Result race = Race.run(IntStream.range(0, 20).<Supplier<Reply>>mapToObj(k ->
                () -> api.book(student, large.seats().get(k), starts.get(k), starts.get(k).plus(Duration.ofHours(2)))).toList());

        report("one student, 20 overlapping slots", race);
        List<Integer> won = IntStream.range(0, 20).filter(k -> race.replies().get(k).status() == 201).boxed().toList();
        assertThat(won).hasSizeBetween(1, policy.maxActiveReservations());
        for (int i : won) {
            for (int j : won) {
                assertThat(i == j || !overlap(starts.get(i), starts.get(j))).as("bookings %d and %d both succeeded", i, j)
                        .isTrue();
            }
        }
        for (int k = 0; k < 20; k++) {
            if (won.contains(k)) {
                continue;
            }
            Reply refused = race.replies().get(k);
            assertThat(refused.status()).isEqualTo(409);
            int index = k;
            if ("OVERLAPPING_RESERVATION".equals(refused.code())) {
                assertThat(won).as("booking %d overlaps one that succeeded", k)
                        .anyMatch(i -> overlap(starts.get(i), starts.get(index)));
            } else {
                assertThat(refused.code()).isEqualTo("RESERVATION_LIMIT_REACHED");
                assertThat(won).as("the quota refuses only once it's full").hasSize(policy.maxActiveReservations());
            }
        }
        assertThat(reservationIds()).containsExactlyInAnyOrderElementsOf(race.createdIds());
        assertDecidedWithoutTransientFailures();
    }

    // ---- C. Many students, many seats ----

    @Test
    void fiftyStudentsBookingFiftySeatsOfOneRoomAtOnceAllGetTheirSeat() throws Exception {
        List<TestUser> students = students(50);

        Race.Result race = Race.run(IntStream.range(0, 50).<Supplier<Reply>>mapToObj(n ->
                () -> api.book(students.get(n), large.seats().get(n), ten, noon)).toList());

        report("50 students, 50 seats of one room", race);
        assertThat(race.withStatus(201)).hasSize(50);
        assertThat(reservationIds()).containsExactlyInAnyOrderElementsOf(race.createdIds());
        assertThat(jdbc.queryForObject("SELECT count(DISTINCT seat_id) FROM reservation", Integer.class)).isEqualTo(50);
        assertDecidedWithoutTransientFailures();
    }

    /**
     * No room-level serialization: eight bookings of different seats of one room hold the room's
     * shared lock, and each its own seat's lock, all at the same moment. The test stops them at their
     * first look at reservations, which comes after both locks, by locking the reservation table, and
     * sees all eight waiting there at once: none of them waited for another.
     */
    @Test
    void bookingsOfDifferentSeatsOfOneRoomHoldItsLockAllAtOnce() throws Exception {
        // Fewer than the pool's 20 connections: each stopped booking holds one, and the check needs another.
        int bookings = 8;
        List<CompletableFuture<Reply>> stopped = new ArrayList<>();
        try (HeldTransaction gate = HeldTransaction.begin(postgres)) {
            gate.execute("LOCK TABLE reservation IN ACCESS EXCLUSIVE MODE");
            for (int n = 0; n < bookings; n++) {
                TestUser student = testUsers.student();
                long seat = large.seats().get(n);
                stopped.add(inBackground(() -> api.book(student, seat, ten, noon)));
            }
            LockWaits.awaitBlocked(jdbc, bookings, "SELECT count(*) FROM reservation");
            gate.rollback();
        }
        for (CompletableFuture<Reply> booking : stopped) {
            booking.get(30, SECONDS).expect(201);
        }
        invariants.assertHold(fixture.clock().instant());
    }

    // ---- D. Bookings and cancellations ----

    /**
     * Ten rounds on one seat and slot: its holder cancels and books it again, while ten other students
     * book it. Whatever the interleaving, the freed slot goes to exactly one of them. A booking that
     * runs into the cancellation still uncommitted waits for it at the exclusion constraint; one that
     * comes before it is refused; the holder's own new booking comes after it, so the slot is never
     * left free. The winner holds the slot in the next round.
     */
    @Test
    void whenAReservationIsCancelledWhileOthersRaceForItsSlotExactlyOneGetsTheSlot() throws Exception {
        long seat = large.seats().getFirst();
        TestUser holder = testUsers.student();
        long held = api.booked(holder, seat, ten, noon);
        int keptByTheHolder = 0;
        for (int round = 1; round <= 10; round++) {
            TestUser cancelling = holder;
            long cancelled = held;
            List<TestUser> others = students(10);
            List<Supplier<Reply>> requests = new ArrayList<>();
            requests.add(() -> {
                api.cancel(cancelling, cancelled).expect(200);
                return api.book(cancelling, seat, ten, noon);
            });
            others.forEach(student -> requests.add(() -> api.book(student, seat, ten, noon)));

            Race.Result race = Race.run(requests);

            report("round " + round + ": a cancellation and 11 bookings of its slot", race);
            assertThat(race.withStatus(201)).as("round %d", round).hasSize(1);
            assertThat(race.except(201)).allSatisfy(reply -> reply.problem(409, "SEAT_ALREADY_RESERVED"));
            assertThat(fixture.row(cancelled)).containsEntry("status", "CANCELLED").containsEntry("version", 1L);
            assertThat(fixture.activeReservationsOnSeat(seat)).isOne();
            int winner = race.replies().indexOf(race.withStatus(201).getFirst());
            keptByTheHolder += winner == 0 ? 1 : 0;
            holder = winner == 0 ? cancelling : others.get(winner - 1);
            held = race.createdIds().getFirst();
        }
        log.info("Cancellation races, 10 rounds: the holder got the slot back {} times, another student {} times",
                keptByTheHolder, 10 - keptByTheHolder);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM reservation WHERE seat_id = ? AND status = 'CANCELLED'",
                Integer.class, seat)).as("every cancellation is kept as history").isEqualTo(10);
        assertDecidedWithoutTransientFailures();
    }

    // ---- E. Bookings and deactivations ----

    /**
     * Ten rounds, each on a new room of ten seats: its deactivation and ten bookings of its seats at
     * once. Either the deactivation takes the room's lock before any booking has committed, and every
     * booking then finds the room inactive (404); or a booking commits first, and the deactivation,
     * which waited for it, finds its reservation and is refused, while every booking succeeds. Nothing
     * in between: no reservation ever ends up in an inactive room.
     */
    @Test
    void aRoomDeactivationRacingTenBookingsEitherComesFirstAndAloneOrIsRefused() throws Exception {
        TestUser admin = testUsers.admin();
        int deactivatedFirst = 0;
        for (int round = 1; round <= 10; round++) {
            ExtraRoom room = fixture.addRoom("BK-RACE-" + round, "08:00", "22:00", 10);
            List<TestUser> students = students(10);
            List<Supplier<Reply>> requests = new ArrayList<>();
            requests.add(() -> api.deactivateRoom(admin, room.id(), 0));
            for (int n = 0; n < 10; n++) {
                TestUser student = students.get(n);
                long seat = room.seats().get(n);
                requests.add(() -> api.book(student, seat, ten, noon));
            }

            Race.Result race = Race.run(requests);

            report("round " + round + ": a room's deactivation and 10 bookings in it", race);
            Reply deactivation = race.replies().getFirst();
            List<Reply> bookings = race.replies().subList(1, 11);
            if (deactivation.status() == 200) {
                deactivatedFirst++;
                assertThat(bookings).allSatisfy(reply -> reply.problem(404, "RESOURCE_NOT_FOUND"));
                assertThat(reservationsInRoom(room.id())).isZero();
            } else {
                deactivation.problem(409, "ROOM_HAS_ACTIVE_RESERVATIONS");
                assertThat(bookings).allSatisfy(reply -> reply.expect(201));
                assertThat(reservationsInRoom(room.id())).isEqualTo(10);
                assertThat(jdbc.queryForMap("SELECT active, version FROM room WHERE id = ?", room.id()))
                        .isEqualTo(Map.of("active", true, "version", 0L));
            }
        }
        log.info("Room deactivation against 10 bookings, 10 rounds: it came first {} times, was refused {} times",
                deactivatedFirst, 10 - deactivatedFirst);
        assertDecidedWithoutTransientFailures();
    }

    /**
     * Ten rounds, each on another seat: its retirement and ten students booking it at once. Either the
     * retirement comes first and every booking finds no seat (404); or one booking commits first, the
     * retirement is refused, and the other nine find the seat taken.
     */
    @Test
    void aSeatRetirementRacingTenBookingsOfTheSeatEitherComesFirstAndAloneOrIsRefused() throws Exception {
        TestUser admin = testUsers.admin();
        int retiredFirst = 0;
        for (int round = 1; round <= 10; round++) {
            long seat = large.seats().get(round);
            List<Supplier<Reply>> requests = new ArrayList<>();
            requests.add(() -> api.retireSeat(admin, seat, 0));
            students(10).forEach(student -> requests.add(() -> api.book(student, seat, ten, noon)));

            Race.Result race = Race.run(requests);

            report("round " + round + ": a seat's retirement and 10 bookings of it", race);
            Reply retirement = race.replies().getFirst();
            List<Reply> bookings = race.replies().subList(1, 11);
            if (retirement.status() == 200) {
                retiredFirst++;
                assertThat(bookings).allSatisfy(reply -> reply.problem(404, "RESOURCE_NOT_FOUND"));
                assertThat(fixture.activeReservationsOnSeat(seat)).isZero();
            } else {
                retirement.problem(409, "SEAT_HAS_ACTIVE_RESERVATIONS");
                assertThat(bookings).filteredOn(reply -> reply.status() == 201).hasSize(1);
                assertThat(bookings).filteredOn(reply -> reply.status() != 201)
                        .allSatisfy(reply -> reply.problem(409, "SEAT_ALREADY_RESERVED"));
                assertThat(fixture.activeReservationsOnSeat(seat)).isOne();
                assertThat(jdbc.queryForMap("SELECT active, version FROM seat WHERE id = ?", seat))
                        .isEqualTo(Map.of("active", true, "version", 0L));
            }
        }
        log.info("Seat retirement against 10 bookings, 10 rounds: it came first {} times, was refused {} times",
                retiredFirst, 10 - retiredFirst);
        assertDecidedWithoutTransientFailures();
    }

    // ---- Everything at once ----

    /**
     * A hundred requests of four kinds, shuffled and released together: bookings by 30 students of 10
     * seats and four slots (so many collide), cancellations of reservations the students already
     * hold, availability checks and lists. Whatever wins, no request fails on the server, each kind
     * gets only its own answers, and the invariants hold.
     */
    @Test
    void aMixedBurstOfBookingsCancellationsAndReadsKeepsEveryInvariant() throws Exception {
        Random random = new Random(14);
        List<TestUser> students = students(30);
        List<Long> existing = new ArrayList<>();
        for (int n = 0; n < 30; n++) {
            existing.add(api.booked(students.get(n), large.seats().get(n), fixture.at(2, "10:00"), fixture.at(2, "12:00")));
        }
        List<Kind> kinds = new ArrayList<>();
        List<Supplier<Reply>> requests = new ArrayList<>();
        for (int i = 0; i < 40; i++) {
            TestUser student = students.get(random.nextInt(30));
            long seat = large.seats().get(30 + random.nextInt(10));
            Instant from = fixture.at(1, List.of("08:00", "10:00", "12:00", "14:00").get(random.nextInt(4)));
            kinds.add(Kind.BOOKING);
            requests.add(() -> api.book(student, seat, from, from.plus(Duration.ofHours(2))));
        }
        for (int n = 0; n < 20; n++) {
            TestUser owner = students.get(n);
            long reservation = existing.get(n);
            kinds.add(Kind.CANCELLATION);
            requests.add(() -> api.cancel(owner, reservation));
        }
        for (int n = 0; n < 20; n++) {
            TestUser student = students.get(n);
            kinds.add(Kind.READ);
            requests.add(() -> api.availability(student, large.id(), ten, noon));
            kinds.add(Kind.READ);
            requests.add(() -> api.get(student, BookingApi.MY_RESERVATIONS));
        }
        List<Integer> order = new ArrayList<>(IntStream.range(0, requests.size()).boxed().toList());
        Collections.shuffle(order, random);

        Race.Result race = Race.run(order.stream().map(requests::get).toList());

        report("100 mixed requests", race);
        Set<String> bookingConflicts = Set.of("SEAT_ALREADY_RESERVED", "OVERLAPPING_RESERVATION", "RESERVATION_LIMIT_REACHED");
        int booked = 0;
        for (int position = 0; position < order.size(); position++) {
            Reply reply = race.replies().get(position);
            switch (kinds.get(order.get(position))) {
                case BOOKING -> {
                    if (reply.status() == 201) {
                        booked++;
                    } else {
                        assertThat(reply.status()).as(reply.body()).isEqualTo(409);
                        assertThat(reply.code()).isIn(bookingConflicts);
                    }
                }
                case CANCELLATION -> reply.expect(200);
                case READ -> reply.expect(200);
            }
        }
        assertThat(reservationIds()).hasSize(30 + booked);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM reservation WHERE status = 'CANCELLED'", Integer.class))
                .isEqualTo(20);
        assertDecidedWithoutTransientFailures();
    }

    // ---- Retries ----

    /**
     * The retry of a deadlock victim is a new transaction, and the aborted one leaves nothing: a
     * writer that locks the seat first and the student second deadlocks with a booking (as in
     * {@code BookingConcurrencyIT}). The first attempt's transaction id is read while it waits; the
     * reservation that's finally written carries another one, PostgreSQL reports the first as aborted,
     * and the counter records one transient failure, retried.
     */
    @Test
    void aBookingRetriedAfterADeadlockIsWrittenByANewTransactionAndTheAbortedOneLeftNothing() throws Exception {
        TestUser student = testUsers.student();
        long seat = catalog.seat(MAIN, "M1");
        long abortedTransaction;
        long id;
        try (HeldTransaction writer = HeldTransaction.begin(postgres)) {
            writer.execute("SET LOCAL deadlock_timeout = '60s'");
            writer.execute("SELECT id FROM seat WHERE id = ? FOR NO KEY UPDATE", seat);
            CompletableFuture<Reply> booking = inBackground(() -> api.book(student, seat, ten, noon));
            LockWaits.awaitBlocked(jdbc, 1, "SELECT * FROM seat");
            // The first attempt locked the student's row before it waited, so it has a transaction id.
            abortedTransaction = jdbc.queryForObject("""
                    SELECT backend_xid::text::bigint FROM pg_stat_activity
                    WHERE wait_event_type = 'Lock' AND query ILIKE 'SELECT * FROM seat%'
                    """, Long.class);

            CompletableFuture<Integer> writerLocksStudent = inBackground(
                    () -> writer.execute("SELECT id FROM app_user WHERE id = ? FOR NO KEY UPDATE", student.id()));
            assertThat(writerLocksStudent.get(30, SECONDS)).as("the writer survived the deadlock").isOne();
            LockWaits.awaitBlocked(jdbc, 1, "SELECT id, role, enabled FROM app_user");
            writer.rollback();
            id = booking.get(30, SECONDS).expect(201).read("$.id", Long.class);
        }

        long writtenBy = jdbc.queryForObject("SELECT xmin::text::bigint FROM reservation WHERE id = ?", Long.class, id);
        assertThat(writtenBy).as("the transaction that wrote the reservation").isNotEqualTo(abortedTransaction);
        assertThat(transactionStatus(abortedTransaction)).isEqualTo("aborted");
        assertThat(transactionStatus(writtenBy)).isEqualTo("committed");
        assertThat(reservationIds()).containsExactly(id);
        assertThat(transientFailures() - transientFailuresBefore).as("one deadlock, retried").isEqualTo(1);
        log.info("Deadlock victim: transaction {} aborted, reservation {} written by transaction {}",
                abortedTransaction, id, writtenBy);
    }

    // ---- Helpers ----

    private enum Kind { BOOKING, CANCELLATION, READ }

    private List<TestUser> students(int count) {
        return IntStream.range(0, count).mapToObj(n -> testUsers.student()).toList();
    }

    private <T> CompletableFuture<T> inBackground(Supplier<T> task) {
        return CompletableFuture.supplyAsync(task, background);
    }

    private List<Long> reservationIds() {
        return jdbc.queryForList("SELECT id FROM reservation ORDER BY id", Long.class);
    }

    private int reservationsInRoom(long roomId) {
        return jdbc.queryForObject("SELECT count(*) FROM reservation r JOIN seat s ON s.id = r.seat_id WHERE s.room_id = ?",
                Integer.class, roomId);
    }

    /** Whether two of the two-hour intervals starting at these instants overlap. */
    private static boolean overlap(Instant first, Instant second) {
        return first.isBefore(second.plus(Duration.ofHours(2))) && second.isBefore(first.plus(Duration.ofHours(2)));
    }

    /** {@code committed}, {@code aborted} or {@code in progress}; the test database's epoch is 0. */
    private String transactionStatus(long transactionId) {
        return jdbc.queryForObject("SELECT pg_xact_status((?)::text::xid8)", String.class, transactionId);
    }

    /** The transient failures the application counted so far: deadlocks and serialization failures, retried or not. */
    private double transientFailures() {
        return meters.find(TransientFailureRetry.FAILURES_METRIC).counters().stream().mapToDouble(Counter::count).sum();
    }

    /** No transaction PostgreSQL aborted for a transient reason, so nothing retried; and every invariant holds. */
    private void assertDecidedWithoutTransientFailures() {
        assertThat(transientFailures() - transientFailuresBefore).as("deadlocks or serialization failures").isZero();
        invariants.assertHold(fixture.clock().instant());
    }

    /** Logs how a race ended and how long it took on this machine; no reply may be a server error. */
    private void report(String race, Race.Result result) {
        log.info("Race for {}: {}", race, result.describe());
        assertThat(result.replies()).as("no server error").noneMatch(reply -> reply.status() >= 500);
    }
}

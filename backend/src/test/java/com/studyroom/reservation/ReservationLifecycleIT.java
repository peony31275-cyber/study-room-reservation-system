package com.studyroom.reservation;

import static com.studyroom.support.BookingApi.ADMIN_RESERVATIONS;
import static com.studyroom.support.BookingApi.MY_RESERVATIONS;
import static com.studyroom.support.BookingApi.RESERVATIONS;
import static com.studyroom.support.BookingFixture.MAIN;
import static com.studyroom.support.BookingFixture.SPARE;
import static org.assertj.core.api.Assertions.assertThat;

import com.jayway.jsonpath.DocumentContext;
import com.studyroom.reservation.ReservationLifecycle.Outcome;
import com.studyroom.reservation.ReservationLifecycle.Result;
import com.studyroom.security.TokenService;
import com.studyroom.support.BookingApi;
import com.studyroom.support.BookingApiTest;
import com.studyroom.support.BookingFixture;
import com.studyroom.support.BookingFixture.Catalog;
import com.studyroom.support.PostgresError;
import com.studyroom.support.ReservationInvariants;
import com.studyroom.user.TestUsers;
import com.studyroom.user.TestUsers.TestUser;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.domain.PageRequest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;

/**
 * The lifecycle job against PostgreSQL, run directly at the instants each test chooses (no test
 * context runs it on a schedule): no-shows and completions on both sides of their boundaries, what a
 * change records and keeps, runs repeated, a run after downtime, a batch of eligible and ineligible
 * reservations together, a row the database refuses, and what the changes mean for the booking rules:
 * the quota, availability, history and deactivation. The races are {@code LifecycleConcurrencyIT}.
 */
@BookingApiTest
@ExtendWith(OutputCaptureExtension.class)
class ReservationLifecycleIT {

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
    private ReservationRepository reservations;

    @Autowired
    private NamedParameterJdbcTemplate namedJdbc;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Autowired
    private MeterRegistry meters;

    @Autowired
    private ApplicationEventPublisher events;

    private BookingApi api;
    private Catalog catalog;
    private TestUser student;
    private Instant ten;
    private Instant noon;
    /** The first instant at which a reservation starting at {@link #ten} is a no-show: a microsecond after 10:15. */
    private Instant afterWindow;

    @BeforeEach
    void startFromTheCatalog() {
        catalog = fixture.reset();
        api = new BookingApi(port, tokens, fixture);
        student = testUsers.student();
        ten = fixture.at(1, "10:00");
        noon = fixture.at(1, "12:00");
        afterWindow = ten.plus(Duration.ofMinutes(15)).plusNanos(1_000);
    }

    // ---- No-shows ----

    @Test
    void aConfirmedReservationNobodyCheckedInToBecomesANoShowTheMicrosecondAfterItsWindowCloses() {
        long id = api.booked(student, seat("M1"), ten, noon);
        Map<String, Object> booked = fixture.row(id);

        Outcome atTheBoundary = lifecycle.run(ten.plus(Duration.ofMinutes(15)));
        assertThat(atTheBoundary.noShows()).isEqualTo(new Result(0, 0, 0, true));
        assertThat(fixture.row(id)).as("the owner may still check in at 10:15:00").isEqualTo(booked);

        Outcome after = lifecycle.run(afterWindow);

        assertThat(after.noShows()).isEqualTo(new Result(1, 0, 0, true));
        assertThat(after.completions()).isEqualTo(new Result(0, 0, 0, true));
        Map<String, Object> row = fixture.row(id);
        assertThat(row).containsEntry("status", "NO_SHOW").containsEntry("version", 1L)
                .containsEntry("checked_in_at", null).containsEntry("cancelled_at", null).containsEntry("cancelled_by", null)
                .containsEntry("user_id", student.id()).containsEntry("seat_id", seat("M1"))
                .containsEntry("start_time", booked.get("start_time")).containsEntry("end_time", booked.get("end_time"))
                .containsEntry("created_at", booked.get("created_at"));
        assertThat(BookingFixture.instant(row.get("updated_at"))).isEqualTo(afterWindow);
        DocumentContext seen = api.get(student, RESERVATIONS + "/" + id).expect(200);
        assertThat(seen.read("$.status", String.class)).isEqualTo("NO_SHOW");
        assertThat(seen.read("$.version", Long.class)).isEqualTo(1L);
        assertThat(seen.read("$.checkedInAt", String.class)).isNull();
    }

    // ---- Completions ----

    @Test
    void aCheckedInReservationIsCompletedAtItsEndAndKeepsItsCheckInTime() {
        long id = api.booked(student, seat("M1"), ten, noon);
        fixture.clock().setInstant(ten.plus(Duration.ofMinutes(5)));
        api.checkIn(student, id).expect(200);
        Map<String, Object> checkedIn = fixture.row(id);

        assertThat(lifecycle.run(noon.minusNanos(1_000)).completions()).isEqualTo(new Result(0, 0, 0, true));
        assertThat(fixture.row(id)).as("a microsecond before its end").isEqualTo(checkedIn);

        Outcome atTheEnd = lifecycle.run(noon);

        assertThat(atTheEnd.completions()).isEqualTo(new Result(1, 0, 0, true));
        assertThat(atTheEnd.noShows()).isEqualTo(new Result(0, 0, 0, true));
        Map<String, Object> row = fixture.row(id);
        assertThat(row).containsEntry("status", "COMPLETED").containsEntry("version", 2L)
                .containsEntry("checked_in_at", checkedIn.get("checked_in_at"))
                .containsEntry("user_id", student.id()).containsEntry("seat_id", seat("M1"))
                .containsEntry("start_time", checkedIn.get("start_time")).containsEntry("end_time", checkedIn.get("end_time"))
                .containsEntry("created_at", checkedIn.get("created_at"));
        assertThat(BookingFixture.instant(row.get("updated_at"))).isEqualTo(noon);
        DocumentContext seen = api.get(student, RESERVATIONS + "/" + id).expect(200);
        assertThat(seen.read("$.status", String.class)).isEqualTo("COMPLETED");
        assertThat(seen.read("$.version", Long.class)).isEqualTo(2L);
        assertThat(seen.read("$.checkedInAt", String.class)).isEqualTo(ten.plus(Duration.ofMinutes(5)).toString());
    }

    // ---- Repeated runs, downtime, batches ----

    @Test
    void runningAgainChangesNothingAndAFinalStatusNeverChangesAgain() {
        TestUser attendee = testUsers.student();
        long noShow = api.booked(student, seat("M1"), ten, noon);
        long completed = api.booked(attendee, seat("M2"), ten, noon);
        fixture.clock().setInstant(ten);
        api.checkIn(attendee, completed).expect(200);

        Outcome first = lifecycle.run(noon);
        assertThat(first.noShows().processed()).isEqualTo(1);
        assertThat(first.completions().processed()).isEqualTo(1);
        Map<Long, Map<String, Object>> settled = rows(List.of(noShow, completed));

        for (Instant later : List.of(noon, noon.plusNanos(1_000), noon.plus(Duration.ofDays(3)))) {
            assertThat(lifecycle.run(later).isQuiet()).as("again at %s", later).isTrue();
            assertThat(rows(List.of(noShow, completed))).isEqualTo(settled);
        }
    }

    @Test
    void theFirstRunAfterDowntimeSettlesEverythingThatBecameDueMeanwhile() {
        // Two days of bookings, some checked in to, others not, and no run until two days later.
        Instant afterDowntime = fixture.at(4, "08:00");
        List<Long> attended = new ArrayList<>();
        List<Long> missed = new ArrayList<>();
        Map<Long, TestUser> owners = new LinkedHashMap<>();
        Map<Long, Instant> starts = new LinkedHashMap<>();
        for (int day = 1; day <= 2; day++) {
            for (String label : List.of("M1", "M2", "M3")) {
                TestUser owner = testUsers.student();
                long morning = api.booked(owner, seat(label), fixture.at(day, "09:00"), fixture.at(day, "10:00"));
                long afternoon = api.booked(owner, seat(label), fixture.at(day, "14:00"), fixture.at(day, "15:00"));
                owners.put(morning, owner);
                starts.put(morning, fixture.at(day, "09:00"));
                (label.equals("M1") ? attended : missed).add(morning);
                missed.add(afternoon);
            }
        }
        for (long id : attended) {
            fixture.clock().setInstant(starts.get(id));
            api.checkIn(owners.get(id), id).expect(200);
        }

        Outcome run = withBatchSize(3).run(afterDowntime);

        assertThat(run.noShows()).isEqualTo(new Result(missed.size(), 0, 0, true));
        assertThat(run.completions()).isEqualTo(new Result(attended.size(), 0, 0, true));
        assertThat(missed).hasSize(10).allSatisfy(id -> assertThat(fixture.row(id))
                .containsEntry("status", "NO_SHOW").containsEntry("version", 1L));
        assertThat(attended).hasSize(2).allSatisfy(id -> assertThat(fixture.row(id))
                .containsEntry("status", "COMPLETED").containsEntry("version", 2L));
        assertThat(jdbc.queryForList("SELECT DISTINCT updated_at FROM reservation", java.sql.Timestamp.class))
                .extracting(java.sql.Timestamp::toInstant).containsExactly(afterDowntime);
        assertThat(withBatchSize(3).run(afterDowntime).isQuiet()).isTrue();
    }

    @Test
    void aLongBacklogIsSettledInBatchesOfTheConfiguredSizeEachInATransactionOfItsOwn() {
        // A week-old backlog, 250 reservations of each kind, back to back on two seats of the spare room.
        Instant weekAgo = ten.minus(Duration.ofDays(7));
        List<Long> confirmed = fixture.insertBackToBack(student.id(), catalog.seat(SPARE, "S1"), weekAgo,
                Duration.ofMinutes(30), 250, "CONFIRMED");
        TestUser attendee = testUsers.student();
        List<Long> checkedIn = fixture.insertBackToBack(attendee.id(), catalog.seat(SPARE, "S2"), weekAgo,
                Duration.ofMinutes(30), 250, "CHECKED_IN");

        Outcome run = lifecycle.run(ten);

        assertThat(run.noShows()).isEqualTo(new Result(250, 0, 0, true));
        assertThat(run.completions()).isEqualTo(new Result(250, 0, 0, true));
        // Rows changed by one transaction share its id (xmin): 100, 100 and 50 of each kind.
        assertThat(transactionsThatChanged(confirmed)).isEqualTo(3);
        assertThat(transactionsThatChanged(checkedIn)).isEqualTo(3);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM reservation WHERE version <> 1 OR status NOT IN ('NO_SHOW', 'COMPLETED')",
                Integer.class)).isZero();
    }

    @Test
    void aBatchChangesOnlyWhatIsDueAndLeavesEverythingElseExactlyAsItWas() {
        Instant at = afterWindow;
        Map<String, Long> rows = new LinkedHashMap<>();
        rows.put("confirmed, its window closed", insert("M1", ten, noon, "CONFIRMED"));
        rows.put("confirmed, ended long ago, never checked in to", insert("S1", fixture.at(0, "08:00"), fixture.at(0, "09:00"),
                "CONFIRMED"));
        rows.put("checked in, ended exactly now", insert("S2", ten.minus(Duration.ofHours(1)), at, "CHECKED_IN"));
        rows.put("checked in, ended earlier", insert("M2", fixture.at(1, "08:00"), ten, "CHECKED_IN"));
        Map<String, Long> untouched = new LinkedHashMap<>();
        untouched.put("confirmed, inside its window", insert("M3", fixture.at(1, "10:30"), noon, "CONFIRMED"));
        untouched.put("confirmed, upcoming", insert("M4", fixture.at(2, "10:00"), fixture.at(2, "12:00"), "CONFIRMED"));
        untouched.put("checked in, under way", insert("M5", ten, noon, "CHECKED_IN"));
        untouched.put("checked in, ends a microsecond from now", insert("S3", ten, at.plusNanos(1_000), "CHECKED_IN"));
        untouched.put("cancelled", insert("M6", fixture.at(1, "08:00"), fixture.at(1, "09:00"), "CANCELLED"));
        untouched.put("a no-show", insert("M7", fixture.at(1, "08:00"), fixture.at(1, "09:00"), "NO_SHOW"));
        untouched.put("completed", insert("M8", fixture.at(1, "08:00"), fixture.at(1, "09:00"), "COMPLETED"));
        Map<Long, Map<String, Object>> before = rows(untouched.values());

        Outcome run = withBatchSize(2).run(at);

        assertThat(run.noShows()).isEqualTo(new Result(2, 0, 0, true));
        assertThat(run.completions()).isEqualTo(new Result(2, 0, 0, true));
        assertThat(fixture.row(rows.get("confirmed, its window closed"))).containsEntry("status", "NO_SHOW");
        assertThat(fixture.row(rows.get("confirmed, ended long ago, never checked in to"))).containsEntry("status", "NO_SHOW");
        assertThat(fixture.row(rows.get("checked in, ended exactly now"))).containsEntry("status", "COMPLETED");
        assertThat(fixture.row(rows.get("checked in, ended earlier"))).containsEntry("status", "COMPLETED");
        assertThat(rows(untouched.values())).isEqualTo(before);
    }

    // ---- A row the database refuses ----

    @Test
    void aReservationTheDatabaseRefusesToChangeDoesNotHoldUpTheOthersAndIsTriedAgainNextRun(CapturedOutput output) {
        List<Long> due = new ArrayList<>();
        for (String label : List.of("M1", "M2", "M3", "M4", "M5")) {
            due.add(fixture.insertReservation(testUsers.student().id(), seat(label), ten, noon, "CONFIRMED"));
        }
        // Created, as far as this clock can tell, after the run: recording it then would make its update
        // time earlier than its creation time, which the table's check reservation_updated_not_before_created
        // refuses. (A clock behind another instance's could do that.)
        long refused = fixture.insertReservation(testUsers.student().id(), seat("M6"), ten, noon, "CONFIRMED",
                afterWindow.plusSeconds(60));
        Map<String, Object> refusedBefore = fixture.row(refused);

        Outcome first = withBatchSize(2).run(afterWindow);

        assertThat(first.noShows()).isEqualTo(new Result(5, 0, 1, true));
        assertThat(due).allSatisfy(id -> assertThat(fixture.row(id)).containsEntry("status", "NO_SHOW").containsEntry("version", 1L));
        assertThat(fixture.row(refused)).isEqualTo(refusedBefore);
        assertThat(output).contains("couldn't record reservation " + refused + " as NO_SHOW", "SQLSTATE 23514",
                "reservation_updated_not_before_created", "It stays CONFIRMED and is tried again next run.")
                .contains("no-shows recorded 5, completions recorded 0, skipped 0 (held by another transaction), failed 1");

        Outcome next = withBatchSize(2).run(afterWindow.plusSeconds(120));

        assertThat(next.noShows()).isEqualTo(new Result(1, 0, 0, true));
        assertThat(fixture.row(refused)).containsEntry("status", "NO_SHOW").containsEntry("version", 1L);
    }

    @ParameterizedTest(name = "{0} to {1}")
    @CsvSource({"CHECKED_IN, NO_SHOW", "COMPLETED, NO_SHOW", "CANCELLED, NO_SHOW", "CONFIRMED, COMPLETED", "NO_SHOW, COMPLETED",
            "CANCELLED, COMPLETED", "NO_SHOW, CHECKED_IN", "COMPLETED, CHECKED_IN", "CANCELLED, CHECKED_IN", "NO_SHOW, CONFIRMED",
            "COMPLETED, CONFIRMED"})
    void theDatabaseRefusesEveryStatusChangeTheLifecycleMustNeverMakeWhoeverTries(String from, String to) {
        // The job's own statements never try these (they name the status they change from); the trigger
        // refuses them from any writer, before the table's checks are even evaluated.
        long id = insert("M1", ten, noon, from);
        Map<String, Object> before = fixture.row(id);

        PostgresError refused = PostgresError.assertRejected(() -> jdbc.update(
                "UPDATE reservation SET status = ?, version = version + 1 WHERE id = ?", to, id),
                PostgresError.INTEGRITY_CONSTRAINT_VIOLATION);

        assertThat(refused.constraint()).isEqualTo("reservation_status_transition_allowed");
        assertThat(fixture.row(id)).isEqualTo(before);
    }

    // ---- The booking rules ----

    @Test
    void aNoShowGivesItsStudentsQuotaBackAndTheRestOfItsTimeToAnyone() {
        long missed = api.booked(student, seat("M1"), ten, noon);
        api.booked(student, seat("M1"), fixture.at(1, "13:00"), fixture.at(1, "14:00"));
        api.booked(student, seat("M1"), fixture.at(2, "10:00"), fixture.at(2, "11:00"));
        TestUser other = testUsers.student();
        Instant tenThirty = fixture.at(1, "10:30");
        Instant laterStart = fixture.at(3, "10:00");
        Instant laterEnd = fixture.at(3, "11:00");
        fixture.clock().setInstant(afterWindow);

        // Until the job has run, the reservation nobody checked in to still holds both: the database decides.
        api.book(student, seat("M2"), laterStart, laterEnd).problem(409, "RESERVATION_LIMIT_REACHED");
        api.book(other, seat("M1"), tenThirty, noon).problem(409, "SEAT_ALREADY_RESERVED");
        assertThat(availableLabels(tenThirty, noon)).doesNotContain("M1");

        assertThat(lifecycle.run(afterWindow).noShows().processed()).isEqualTo(1);

        assertThat(fixture.row(missed)).containsEntry("status", "NO_SHOW");
        assertThat(availableLabels(tenThirty, noon)).contains("M1");
        api.book(other, seat("M1"), tenThirty, noon).expect(201);
        api.book(student, seat("M2"), laterStart, laterEnd).expect(201);
        new ReservationInvariants(jdbc, fixture.policy()).assertHold(afterWindow);
    }

    @Test
    void aCheckedInReservationCountsTowardsTheQuotaUntilItEndsEvenBeforeTheJobCompletesIt() {
        long attending = api.booked(student, seat("M1"), ten, noon);
        api.booked(student, seat("M2"), fixture.at(1, "13:00"), fixture.at(1, "14:00"));
        api.booked(student, seat("M3"), fixture.at(2, "10:00"), fixture.at(2, "11:00"));
        Instant laterStart = fixture.at(3, "10:00");
        Instant laterEnd = fixture.at(3, "11:00");
        fixture.clock().setInstant(ten);
        api.checkIn(student, attending).expect(200);

        fixture.clock().setInstant(noon.minusNanos(1_000));
        api.book(student, seat("M4"), laterStart, laterEnd).problem(409, "RESERVATION_LIMIT_REACHED");

        // Ended, though still CHECKED_IN until the job runs: an ended reservation no longer counts.
        fixture.clock().setInstant(noon);
        assertThat(fixture.row(attending)).containsEntry("status", "CHECKED_IN");
        api.book(student, seat("M4"), laterStart, laterEnd).expect(201);
        assertThat(lifecycle.run(noon).completions().processed()).isEqualTo(1);
    }

    @Test
    void completedAndNoShowReservationsStayInTheHistoryOfTheirOwnerAndOfAdministrators() {
        long attended = api.booked(student, seat("M1"), ten, noon);
        long missed = api.booked(student, seat("M2"), fixture.at(1, "13:00"), fixture.at(1, "14:00"));
        Instant evening = fixture.at(1, "18:00");
        fixture.clock().setInstant(ten);
        api.checkIn(student, attended).expect(200);
        lifecycle.run(evening);
        fixture.clock().setInstant(evening);

        DocumentContext mine = api.get(student, MY_RESERVATIONS + "?status=COMPLETED&status=NO_SHOW&sort=startTime,asc")
                .expect(200);
        assertThat(mine.read("$.content[*].id", List.class)).containsExactly((int) attended, (int) missed);
        assertThat(mine.read("$.content[*].status", List.class)).containsExactly("COMPLETED", "NO_SHOW");
        assertThat(mine.read("$.content[*].version", List.class)).containsExactly(2, 1);
        assertThat(mine.read("$.content[0].checkedInAt", String.class)).isEqualTo(ten.toString());
        // The repository's history: whatever is over, newest first.
        assertThat(reservations.findHistoryOfUser(student.id(), evening, PageRequest.of(0, 10)).map(Reservation::getId)
                .getContent()).containsExactly(missed, attended);

        DocumentContext search = api.get(testUsers.admin(), ADMIN_RESERVATIONS + "?userId=" + student.id()
                + "&status=COMPLETED&status=NO_SHOW&sort=startTime,asc").expect(200);
        assertThat(search.read("$.content[*].status", List.class)).containsExactly("COMPLETED", "NO_SHOW");
        assertThat(search.read("$.content[*].updatedAt", List.class)).containsOnly(evening.toString());
        assertThat(search.read("$.content[*].version", List.class)).containsExactly(2, 1);
        assertThat(search.read("$.content[*].owner.id", List.class)).containsOnly((int) student.id());
    }

    @Test
    void aNoShowNoLongerKeepsItsSeatFromBeingRetiredWhileACheckedInReservationStillDoes() {
        TestUser attendee = testUsers.student();
        api.booked(student, seat("M1"), ten, noon);
        long attending = api.booked(attendee, seat("M2"), ten, noon);
        fixture.clock().setInstant(ten);
        api.checkIn(attendee, attending).expect(200);
        fixture.clock().setInstant(afterWindow);
        TestUser admin = testUsers.admin();

        api.retireSeat(admin, seat("M1"), seatVersion("M1")).problem(409, "SEAT_HAS_ACTIVE_RESERVATIONS");
        lifecycle.run(afterWindow);

        api.retireSeat(admin, seat("M1"), seatVersion("M1")).expect(200);
        api.retireSeat(admin, seat("M2"), seatVersion("M2")).problem(409, "SEAT_HAS_ACTIVE_RESERVATIONS");
    }

    // ---- What a run reports ----

    @Test
    void aRunWithNothingDueSaysNothingAndOneWithChangesLogsOneLineOfCounts(CapturedOutput output) {
        TestUser attendee = testUsers.student();
        api.booked(student, seat("M1"), ten, noon);
        long attending = api.booked(attendee, seat("M2"), ten, noon);
        fixture.clock().setInstant(ten);
        api.checkIn(attendee, attending).expect(200);

        lifecycle.run(ten);
        assertThat(output).doesNotContain("Reservation lifecycle at");

        lifecycle.run(noon);

        assertThat(output).containsOnlyOnce("Reservation lifecycle at")
                .contains("Reservation lifecycle at " + noon + ": no-shows recorded 1, completions recorded 1, skipped 0 "
                        + "(held by another transaction), failed 0, in ")
                .doesNotContain(student.email(), attendee.email());
    }

    @Test
    void everyChangeIsCountedAndEveryRunTimed() {
        double noShowsBefore = counted("no-show", "processed");
        double completionsBefore = counted("completion", "processed");
        long runsBefore = meters.timer(ReservationLifecycle.RUNS_METRIC).count();
        TestUser attendee = testUsers.student();
        api.booked(student, seat("M1"), ten, noon);
        api.booked(testUsers.student(), seat("M3"), ten, noon);
        long attending = api.booked(attendee, seat("M2"), ten, noon);
        fixture.clock().setInstant(ten);
        api.checkIn(attendee, attending).expect(200);

        lifecycle.run(noon);
        lifecycle.run(noon);

        assertThat(counted("no-show", "processed") - noShowsBefore).isEqualTo(2.0);
        assertThat(counted("completion", "processed") - completionsBefore).isEqualTo(1.0);
        assertThat(meters.timer(ReservationLifecycle.RUNS_METRIC).count()).isEqualTo(runsBefore + 2);
    }

    // ---- Helpers ----

    private long seat(String label) {
        return catalog.seat(MAIN, label);
    }

    /** A reservation inserted directly, for a student of its own, on a seat of the main room or, for S labels, the spare one. */
    private long insert(String label, Instant start, Instant end, String status) {
        long seatId = label.startsWith("S") ? catalog.seat(SPARE, label) : seat(label);
        return fixture.insertReservation(testUsers.student().id(), seatId, start, end, status);
    }

    /** The job as configured, but with batches of this size. */
    private ReservationLifecycle withBatchSize(int batchSize) {
        return new ReservationLifecycle(namedJdbc, transactionManager, fixture.policy(),
                new LifecycleSettings(false, Duration.ofMinutes(1), batchSize), new SimpleMeterRegistry(), events);
    }

    private Map<Long, Map<String, Object>> rows(Iterable<Long> ids) {
        Map<Long, Map<String, Object>> rows = new LinkedHashMap<>();
        ids.forEach(id -> rows.put(id, fixture.row(id)));
        return rows;
    }

    /** How many transactions last changed these rows. */
    private int transactionsThatChanged(List<Long> ids) {
        return jdbc.queryForObject("SELECT count(DISTINCT xmin::text) FROM reservation WHERE id = ANY (?)", Integer.class,
                (Object) ids.toArray(Long[]::new));
    }

    private List<String> availableLabels(Instant start, Instant end) {
        return api.availability(student, catalog.room(MAIN), start, end).expect(200).read("$.availableSeats[*].label", List.class);
    }

    private long seatVersion(String label) {
        return jdbc.queryForObject("SELECT version FROM seat WHERE id = ?", Long.class, seat(label));
    }

    private double counted(String transition, String outcome) {
        Counter counter = meters.find(ReservationLifecycle.RESERVATIONS_METRIC)
                .tags("transition", transition, "outcome", outcome).counter();
        return counter == null ? 0 : counter.count();
    }
}

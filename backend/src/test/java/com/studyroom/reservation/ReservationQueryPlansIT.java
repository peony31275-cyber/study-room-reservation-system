package com.studyroom.reservation;

import static org.assertj.core.api.Assertions.assertThat;

import com.studyroom.support.PostgresJpaTest;
import com.studyroom.support.SqlStatementRecorder;
import java.time.Instant;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.data.domain.PageRequest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

/**
 * Which index serves each repository query, read from PostgreSQL's own plans ({@code EXPLAIN}).
 *
 * <p>These are plan checks, not performance measurements: they show that each query has the index
 * its documentation names, and that the overlap queries really match the exclusion constraints'
 * partial GiST indexes (same range expression, statuses the planner can prove). With only a few
 * rows, any plan is as good as another: with 80 active reservations, the planner served a seat's
 * overlap query from the student index as readily as from the seat index, since the two cost the
 * same. So each test first builds a realistic shape: 40 students on 40 seats, 50 days of completed
 * reservations each (2,000 rows of history), and a fully booked 14-day horizon of six one-hour slots
 * a day (3,360 active reservations). Then it gathers statistics with {@code ANALYZE}, as autovacuum
 * would. Sequential scans are switched off for the transaction, so a query that no index can serve
 * shows a sequential scan anyway.
 *
 * <p>The JPQL queries are explained in exactly the SQL that Hibernate sends, recorded with
 * {@link SqlStatementRecorder}. Everything is rolled back afterwards. ({@code ANALYZE} leaves its
 * row estimates behind in this throwaway container, which changes no query's results.)
 */
@PostgresJpaTest
@Import(SqlStatementRecorder.Registration.class)
class ReservationQueryPlansIT {

    private static final Logger log = LoggerFactory.getLogger(ReservationQueryPlansIT.class);
    private static final AtomicInteger SEQUENCE = new AtomicInteger();
    private static final OffsetDateTime NOW = OffsetDateTime.parse("2026-11-20T09:00:00Z");

    @Autowired
    private ReservationRepository reservations;

    @Autowired
    private DataSource dataSource;

    private JdbcTemplate jdbc;
    private NamedParameterJdbcTemplate namedJdbc;

    private long student;
    private long seat;
    private long room;

    @BeforeEach
    void createARealisticAmountOfHistory() {
        jdbc = new JdbcTemplate(dataSource);
        namedJdbc = new NamedParameterJdbcTemplate(dataSource);
        String run = "plan" + SEQUENCE.incrementAndGet();
        room = jdbc.queryForObject("""
                INSERT INTO room (code, name, floor, room_type, opens_at, closes_at, created_at, updated_at)
                VALUES (upper(?), 'Plan Room', 1, 'QUIET', TIME '07:00', TIME '23:00', now(), now())
                RETURNING id
                """, Long.class, run);
        List<Long> students = jdbc.queryForList("""
                INSERT INTO app_user (email, password_hash, full_name, role, created_at, updated_at)
                SELECT ? || '-' || g || '@example.com', 'not-a-real-hash', 'Plan Student', 'STUDENT', now(), now()
                FROM generate_series(1, 40) AS g
                RETURNING id
                """, Long.class, run);
        List<Long> seats = jdbc.queryForList("""
                INSERT INTO seat (room_id, label, created_at, updated_at)
                SELECT ?, 'P' || g, now(), now() FROM generate_series(1, 40) AS g
                RETURNING id
                """, Long.class, room);
        int history = jdbc.update("""
                WITH students AS (SELECT id, row_number() OVER (ORDER BY id) AS n FROM app_user WHERE email LIKE ? || '-%'),
                     seats AS (SELECT id, row_number() OVER (ORDER BY id) AS n FROM seat WHERE room_id = ?)
                INSERT INTO reservation (user_id, seat_id, start_time, end_time, status, checked_in_at, created_at, updated_at)
                SELECT students.id, seats.id, day, day + INTERVAL '1 hour', 'COMPLETED', day, day, day
                FROM students JOIN seats USING (n)
                CROSS JOIN generate_series(TIMESTAMPTZ '2026-09-01 10:00+00', TIMESTAMPTZ '2026-10-20 10:00+00',
                                           INTERVAL '1 day') AS day
                """, run, room);
        // A fully booked horizon: every seat, six one-hour slots a day, for the next 14 days.
        int active = jdbc.update("""
                WITH students AS (SELECT id, row_number() OVER (ORDER BY id) AS n FROM app_user WHERE email LIKE ? || '-%'),
                     seats AS (SELECT id, row_number() OVER (ORDER BY id) AS n FROM seat WHERE room_id = ?)
                INSERT INTO reservation (user_id, seat_id, start_time, end_time, status, created_at, updated_at)
                SELECT students.id, seats.id, slot, slot + INTERVAL '1 hour', 'CONFIRMED', now(), now()
                FROM students JOIN seats USING (n)
                CROSS JOIN generate_series(TIMESTAMPTZ '2026-11-20 00:00+00', TIMESTAMPTZ '2026-12-03 00:00+00',
                                           INTERVAL '1 day') AS day
                CROSS JOIN generate_series(8, 18, 2) AS hour
                CROSS JOIN LATERAL (SELECT day + make_interval(hours => hour) AS slot) AS slots
                """, run, room);
        assertThat(history).isEqualTo(2_000);
        assertThat(active).isEqualTo(40 * 14 * 6);
        student = students.get(0);
        seat = seats.get(0);
        jdbc.execute("ANALYZE reservation");
        jdbc.execute("SET LOCAL enable_seqscan = off");
    }

    @Test
    void theSeatOverlapQueryIsServedByTheSeatsExclusionConstraintIndex() {
        String plan = explainNative(ReservationRepository.ACTIVE_ON_SEAT_OVERLAPPING, Map.of(
                "seatId", seat, "from", NOW, "to", NOW.plusHours(3)));

        assertThat(plan).containsPattern("(Index Scan using|Bitmap Index Scan on) reservation_seat_no_overlap");
    }

    @Test
    void theStudentOverlapQueryIsServedByTheStudentsExclusionConstraintIndex() {
        String plan = explainNative(ReservationRepository.ACTIVE_OF_USER_OVERLAPPING, Map.of(
                "userId", student, "from", NOW, "to", NOW.plusHours(3)));

        assertThat(plan).containsPattern("(Index Scan using|Bitmap Index Scan on) reservation_user_no_overlap");
    }

    @Test
    void theOverlapQueriesReallyFindTheActiveReservations() {
        // The plan checks above mean nothing if the queries find nothing in this data.
        Instant from = NOW.toInstant();
        Instant to = NOW.plusHours(3).toInstant();

        assertThat(reservations.findActiveOnSeatOverlapping(seat, from, to)).singleElement()
                .satisfies(reservation -> assertThat(reservation.getStatus()).isEqualTo(ReservationStatus.CONFIRMED));
        assertThat(reservations.findActiveOfUserOverlapping(student, from, to)).hasSize(1);
    }

    @Test
    void theQuotaCountIsServedByTheStudentsExclusionConstraintIndex() {
        String plan = explainNative(ReservationRepository.NOT_ENDED_OF_USER, Map.of("userId", student, "now", NOW));

        assertThat(plan).containsPattern("(Index Scan using|Index Only Scan using|Bitmap Index Scan on) reservation_user_no_overlap");
    }

    @Test
    void aSeatsBlockingReservationsAreFoundThroughTheSeatsExclusionConstraintIndex() {
        String plan = explainNative(ReservationRepository.NOT_ENDED_ON_SEAT, Map.of("seatId", seat, "now", NOW));

        assertThat(plan).containsPattern("(Index Scan using|Index Only Scan using|Bitmap Index Scan on) reservation_seat_no_overlap");
    }

    @Test
    void aRoomsBlockingReservationsAndItsTakenSeatsComeFromAnExclusionConstraintIndexNeverFromHistory() {
        String blocking = explainNative(ReservationRepository.NOT_ENDED_IN_ROOM, Map.of("roomId", room, "now", NOW));
        String occupied = explainNative(ReservationRepository.OCCUPIED_SEATS_OF_ROOM, Map.of("roomId", room,
                "from", NOW.plusHours(1), "to", NOW.plusHours(2)));

        // Either GiST index holds active rows only, whatever the history; neither B-tree is read.
        for (String plan : List.of(blocking, occupied)) {
            assertThat(plan).containsPattern("reservation_(seat|user)_no_overlap")
                    .doesNotContain("Seq Scan on reservation", "reservation_seat_start_idx", "reservation_user_start_idx");
        }
    }

    @Test
    void theReservationsNewOpeningHoursWouldLeaveOutAreCountedFromAnExclusionConstraintIndexNeverFromHistory() {
        String plan = explainNative(ReservationRepository.NOT_ENDED_IN_ROOM_OUTSIDE_HOURS, Map.of("roomId", room,
                "opensAt", LocalTime.of(8, 0), "closesAt", LocalTime.of(22, 0), "zone", "America/Los_Angeles", "now", NOW));

        assertThat(plan).containsPattern("reservation_(seat|user)_no_overlap")
                .doesNotContain("Seq Scan on reservation", "reservation_seat_start_idx", "reservation_user_start_idx");
    }

    @Test
    void theReservationsNewOpeningHoursWouldLeaveOutAreReadInTheZonesLocalTime() {
        Instant now = NOW.toInstant();
        String losAngeles = "America/Los_Angeles";

        // The slots start at 08:00 to 18:00 UTC, an hour each: 00:00 to 10:00 in Los Angeles, at -08:00 all
        // fortnight. The first, 08:00 UTC on the first day, ends at now.
        assertThat(reservations.countNotEndedInRoomOutsideHours(room, LocalTime.of(0, 0), LocalTime.of(23, 0), losAngeles, now))
                .isZero();
        assertThat(reservations.countNotEndedInRoomOutsideHours(room, LocalTime.of(1, 0), LocalTime.of(23, 0), losAngeles, now))
                .as("the 00:00 slots, but the one that has ended").isEqualTo(40 * (14 - 1));
        assertThat(reservations.countNotEndedInRoomOutsideHours(room, LocalTime.of(0, 0), LocalTime.of(10, 30), losAngeles, now))
                .as("the 10:00 slots, which end at 11:00").isEqualTo(40 * 14);
        // The same hours read in UTC hold every slot: the zone decides.
        assertThat(reservations.countNotEndedInRoomOutsideHours(room, LocalTime.of(8, 0), LocalTime.of(19, 0), "UTC", now))
                .isZero();
        assertThat(reservations.countNotEndedInRoomOutsideHours(room, LocalTime.of(8, 0), LocalTime.of(19, 0), losAngeles, now))
                .as("00:00 to 06:00 in Los Angeles").isEqualTo(40 * (14 * 4 - 1));
    }

    @Test
    void theNotEndedQueriesTreatAnEndAtNowAsEndedAndFindTheRightRows() {
        Instant now = NOW.toInstant();

        // 14 days of six one-hour slots, of which the first, 08:00 to 09:00 on the first day, ends at now.
        assertThat(reservations.countNotEndedOfUser(student, now)).isEqualTo(14 * 6 - 1);
        assertThat(reservations.existsNotEndedOnSeat(seat, now)).isTrue();
        assertThat(reservations.existsNotEndedInRoom(room, now)).isTrue();
        assertThat(reservations.existsNotEndedInRoom(room, NOW.plusDays(30).toInstant())).isFalse();
        // Every seat has a 10:00 slot; between 09:00 and 10:00 none is taken, the slots on either side
        // only touching the interval.
        assertThat(reservations.findOccupiedSeatIdsOfRoom(room, NOW.plusHours(1).toInstant(), NOW.plusHours(2).toInstant()))
                .hasSize(40).doesNotHaveDuplicates();
        assertThat(reservations.findOccupiedSeatIdsOfRoom(room, now, NOW.plusHours(1).toInstant())).isEmpty();
    }

    @Test
    void aStudentsReservationsAreServedByTheirBtreeIndex() {
        List<String> statements = SqlStatementRecorder.record(
                () -> reservations.findAllOfUser(student, PageRequest.of(0, 20)));

        assertThat(explainRecorded(statements.getFirst(), student, 20))
                .containsPattern("Index Scan( Backward)? using reservation_user_start_idx");
    }

    @Test
    void aStudentsHistoryIsServedByTheirBtreeIndex() {
        List<String> statements = SqlStatementRecorder.record(
                () -> reservations.findHistoryOfUser(student, NOW.toInstant(), PageRequest.of(0, 20)));

        assertThat(explainRecorded(statements.getFirst(), student, NOW, 20))
                .containsPattern("Index Scan( Backward)? using reservation_user_start_idx");
    }

    @Test
    void aSeatsReservationsAreServedByItsBtreeIndex() {
        List<String> statements = SqlStatementRecorder.record(
                () -> reservations.findAllOfSeat(seat, PageRequest.of(0, 20)));

        assertThat(explainRecorded(statements.getFirst(), seat, 20))
                .containsPattern("Index Scan( Backward)? using reservation_seat_start_idx");
    }

    @Test
    void theLifecycleJobsStatementsAreServedByAnExclusionConstraintIndexNeverByHistory() {
        // The job needed no index of its own (V3 left the question to Step 15): its range conditions
        // are written for the partial GiST indexes, which hold active reservations only.
        Map<String, Object> parameters = Map.of("cutoff", NOW, "now", NOW, "excluded", new Long[] {1L, 2L}, "limit", 100);
        for (ReservationLifecycle.Transition transition : ReservationLifecycle.Transition.values()) {
            for (String sql : List.of(transition.settleBatch, transition.candidates, transition.countDue)) {
                assertThat(explainNative(sql, parameters)).as("%s: %s", transition, sql)
                        .containsPattern("(Index Scan using|Index Only Scan using|Bitmap Index Scan on) reservation_(seat|user)_no_overlap")
                        .doesNotContain("Seq Scan on reservation", "reservation_seat_start_idx", "reservation_user_start_idx");
            }
            // One reservation, by its primary key: the fallback when a batch fails.
            assertThat(explainNative(transition.settleOne, Map.of("id", 1L, "cutoff", NOW, "now", NOW)))
                    .contains("reservation_pkey").doesNotContain("Seq Scan on reservation");
        }
    }

    @Test
    void theLifecycleJobFindsExactlyTheReservationsThatAreDue() {
        // At 09:00 UTC on the first day of the horizon, only its 08:00 slots, one per seat, started more
        // than 15 minutes ago; none is checked in, and the 2,000 completed ones are history.
        Map<String, Object> noShows = Map.of("cutoff", NOW.minusMinutes(15), "excluded", new Long[0]);
        Map<String, Object> completions = Map.of("cutoff", NOW, "excluded", new Long[0]);

        assertThat(namedJdbc.queryForObject(ReservationLifecycle.Transition.NO_SHOW.countDue, noShows, Integer.class))
                .isEqualTo(40);
        assertThat(namedJdbc.queryForObject(ReservationLifecycle.Transition.COMPLETION.countDue, completions, Integer.class))
                .isZero();
        // At the 08:00 slots' closing instant itself they aren't due yet: the owner may still check in.
        assertThat(namedJdbc.queryForObject(ReservationLifecycle.Transition.NO_SHOW.countDue,
                Map.of("cutoff", NOW.minusMinutes(60), "excluded", new Long[0]), Integer.class)).isZero();
    }

    @Test
    void reservationsByStatusAloneHaveNoIndexOnPurpose() {
        // See V3__create_reservation.sql: no index on the status alone. The lifecycle job (Step 15),
        // whose index this was left to, is served by the GiST indexes instead (above). So this reads
        // the table, and the plan says so even with sequential scans switched off.
        List<String> statements = SqlStatementRecorder.record(
                () -> reservations.findAllWithStatus(ReservationStatus.CANCELLED, PageRequest.of(0, 20)));

        assertThat(explainRecorded(statements.getFirst(), ReservationStatus.CANCELLED.name(), 20))
                .contains("Seq Scan on reservation");
    }

    @Test
    void theRepositorySendsTheWhereClauseAndTheOrderToTheDatabase() {
        // Filtering, ordering and paging happen in SQL: one statement for the page, one for the total.
        List<String> statements = SqlStatementRecorder.record(
                () -> reservations.findAllOfUser(student, PageRequest.of(0, 20)));

        assertThat(statements).hasSize(2);
        assertThat(statements.getFirst())
                .contains("where r1_0.user_id=?")
                .contains("order by r1_0.start_time desc,r1_0.id desc")
                .containsPattern("(fetch first \\? rows only|limit \\?)");
        assertThat(statements.get(1)).startsWith("select count(");
    }

    /** The plan of a native query, with its named parameters bound the way the repository binds them. */
    private String explainNative(String sql, Map<String, Object> parameters) {
        return logged(String.join("\n", namedJdbc.queryForList("EXPLAIN " + sql, parameters, String.class)));
    }

    /** The plan of a statement Hibernate sent, with its {@code ?} parameters bound in order. */
    private String explainRecorded(String sql, Object... parameters) {
        assertThat(sql.chars().filter(character -> character == '?').count())
                .as("parameters of: %s", sql)
                .isEqualTo(parameters.length);
        Object[] bound = new Object[parameters.length];
        for (int i = 0; i < parameters.length; i++) {
            bound[i] = parameters[i] instanceof Instant instant ? instant.atOffset(ZoneOffset.UTC) : parameters[i];
        }
        return logged(String.join("\n", jdbc.queryForList("EXPLAIN " + sql, String.class, bound)));
    }

    /** Puts the plan in the build log on one line, so that a run shows what the planner chose. */
    private static String logged(String plan) {
        log.info("Plan: {}", plan.lines().map(String::strip).collect(Collectors.joining(" | ")));
        return plan;
    }
}

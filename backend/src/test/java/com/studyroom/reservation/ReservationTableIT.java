package com.studyroom.reservation;

import static com.studyroom.reservation.ReservationStatus.CANCELLED;
import static com.studyroom.reservation.ReservationStatus.CHECKED_IN;
import static com.studyroom.reservation.ReservationStatus.COMPLETED;
import static com.studyroom.reservation.ReservationStatus.CONFIRMED;
import static com.studyroom.reservation.ReservationStatus.NO_SHOW;
import static com.studyroom.support.PostgresError.CHECK_VIOLATION;
import static com.studyroom.support.PostgresError.EXCLUSION_VIOLATION;
import static com.studyroom.support.PostgresError.FOREIGN_KEY_VIOLATION;
import static com.studyroom.support.PostgresError.INTEGRITY_CONSTRAINT_VIOLATION;
import static com.studyroom.support.PostgresError.NOT_NULL_VIOLATION;
import static com.studyroom.support.PostgresError.RESTRICT_VIOLATION;
import static com.studyroom.support.PostgresError.assertRejected;
import static org.assertj.core.api.Assertions.assertThat;

import com.studyroom.support.PostgresJpaTest;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * The {@code reservation} table as Flyway creates it, exercised with plain SQL.
 *
 * <p>Nothing here goes through JPA or the {@link Reservation} entity, so every test proves a rule
 * that holds in PostgreSQL itself, for any writer: the exclusion constraints, the half-open
 * intervals, the statuses that block, the lifecycle, the foreign keys. Each test triggers at most
 * one database error, because PostgreSQL aborts the (rolled-back) test transaction after an error.
 *
 * <p>Times are on 2026-11-20, in UTC. Unless a test says otherwise, the first reservation is
 * 10:00 to 12:00, and a later one is checked against it.
 */
@PostgresJpaTest
class ReservationTableIT {

    private static final AtomicInteger SEQUENCE = new AtomicInteger();

    @Autowired
    private DataSource dataSource;

    private JdbcTemplate jdbc;

    private long studentA;
    private long studentB;
    private long admin;
    private long seatA1;
    private long seatA2;

    @BeforeEach
    void setUp() {
        jdbc = new JdbcTemplate(dataSource);
        long roomId = insertRoom("RES-T" + SEQUENCE.incrementAndGet());
        seatA1 = insertSeat(roomId, "A1");
        seatA2 = insertSeat(roomId, "A2");
        studentA = insertUser("STUDENT");
        studentB = insertUser("STUDENT");
        admin = insertUser("ADMIN");
    }

    // ---- Schema created by Flyway ----

    @Test
    void reservationTableHasTheExpectedColumns() {
        assertThat(columnsOf("reservation")).containsExactly(
                "id | bigint | null | nullable=NO | default=null | identity=BY DEFAULT",
                "user_id | bigint | null | nullable=NO | default=null | identity=null",
                "seat_id | bigint | null | nullable=NO | default=null | identity=null",
                "start_time | timestamp with time zone | null | nullable=NO | default=null | identity=null",
                "end_time | timestamp with time zone | null | nullable=NO | default=null | identity=null",
                "status | character varying | 16 | nullable=NO | default=null | identity=null",
                "checked_in_at | timestamp with time zone | null | nullable=YES | default=null | identity=null",
                "cancelled_at | timestamp with time zone | null | nullable=YES | default=null | identity=null",
                "cancelled_by | bigint | null | nullable=YES | default=null | identity=null",
                "cancellation_reason | character varying | 255 | nullable=YES | default=null | identity=null",
                "created_at | timestamp with time zone | null | nullable=NO | default=null | identity=null",
                "updated_at | timestamp with time zone | null | nullable=NO | default=null | identity=null",
                "version | bigint | null | nullable=NO | default=0 | identity=null");
    }

    @Test
    void hasTheExpectedKeysAndConstraints() {
        List<String> constraints = jdbc.queryForList("""
                SELECT conname || ' (' || contype::text || ')'
                FROM pg_constraint
                WHERE conrelid = 'reservation'::regclass AND contype IN ('p', 'u', 'f', 'c', 'x')
                """, String.class);

        assertThat(constraints).containsExactlyInAnyOrder(
                "reservation_pkey (p)",
                "reservation_user_fk (f)",
                "reservation_seat_fk (f)",
                "reservation_cancelled_by_fk (f)",
                "reservation_end_after_start (c)",
                "reservation_status_valid (c)",
                "reservation_checked_in_at_matches_status (c)",
                "reservation_cancelled_at_matches_status (c)",
                "reservation_cancellation_only_when_cancelled (c)",
                "reservation_cancellation_reason_not_blank (c)",
                "reservation_updated_not_before_created (c)",
                "reservation_seat_no_overlap (x)",
                "reservation_user_no_overlap (x)");
    }

    @Test
    void foreignKeysReferenceAccountsAndSeatsWithDeleteRestricted() {
        assertThat(jdbc.queryForList("""
                        SELECT conname || ': ' || pg_get_constraintdef(oid)
                        FROM pg_constraint
                        WHERE contype = 'f' AND conrelid = 'reservation'::regclass
                        ORDER BY conname
                        """, String.class))
                .containsExactly(
                        "reservation_cancelled_by_fk: FOREIGN KEY (cancelled_by) REFERENCES app_user(id) ON DELETE RESTRICT",
                        "reservation_seat_fk: FOREIGN KEY (seat_id) REFERENCES seat(id) ON DELETE RESTRICT",
                        "reservation_user_fk: FOREIGN KEY (user_id) REFERENCES app_user(id) ON DELETE RESTRICT");
    }

    @Test
    void theExclusionConstraintsCompareHalfOpenRangesOfActiveReservations() {
        assertThat(jdbc.queryForList("""
                        SELECT conname || ': ' || pg_get_constraintdef(oid)
                        FROM pg_constraint
                        WHERE contype = 'x' AND conrelid = 'reservation'::regclass
                        ORDER BY conname
                        """, String.class))
                .containsExactly(
                        "reservation_seat_no_overlap: EXCLUDE USING gist (seat_id WITH =, "
                                + "tstzrange(start_time, end_time, '[)'::text) WITH &&) "
                                + "WHERE (((status)::text = ANY ((ARRAY['CONFIRMED'::character varying, "
                                + "'CHECKED_IN'::character varying])::text[])))",
                        "reservation_user_no_overlap: EXCLUDE USING gist (user_id WITH =, "
                                + "tstzrange(start_time, end_time, '[)'::text) WITH &&) "
                                + "WHERE (((status)::text = ANY ((ARRAY['CONFIRMED'::character varying, "
                                + "'CHECKED_IN'::character varying])::text[])))");
    }

    @Test
    void theConstraintsCombineBtreeGistEqualityWithTheRangeOperatorClass() {
        assertThat(jdbc.queryForObject("SELECT count(*) FROM pg_extension WHERE extname = 'btree_gist'", Integer.class))
                .isEqualTo(1);
        // The first column compares ids with btree_gist's int8 operator class, the second compares
        // ranges with PostgreSQL's own.
        assertThat(jdbc.queryForList("""
                        SELECT i.indexrelid::regclass::text || ': ' || first.opcname || ', ' || second.opcname
                        FROM pg_index i
                        JOIN pg_opclass first ON first.oid = i.indclass[0]
                        JOIN pg_opclass second ON second.oid = i.indclass[1]
                        WHERE i.indrelid = 'reservation'::regclass AND i.indexrelid::regclass::text LIKE '%no_overlap'
                        ORDER BY 1
                        """, String.class))
                .containsExactly(
                        "reservation_seat_no_overlap: gist_int8_ops, range_ops",
                        "reservation_user_no_overlap: gist_int8_ops, range_ops");
    }

    @Test
    void hasExactlyTheIntendedIndexes() {
        // The primary key, the exclusion constraints' partial GiST indexes, and two B-tree indexes for
        // the queries over every status (a user's reservations, a seat's). Nothing on status alone,
        // and nothing on cancelled_by (see V3__create_reservation.sql).
        assertThat(jdbc.queryForList("""
                        SELECT indexdef FROM pg_indexes
                        WHERE schemaname = current_schema() AND tablename = 'reservation'
                        ORDER BY indexname
                        """, String.class))
                .containsExactly(
                        "CREATE UNIQUE INDEX reservation_pkey ON public.reservation USING btree (id)",
                        "CREATE INDEX reservation_seat_no_overlap ON public.reservation USING gist "
                                + "(seat_id, tstzrange(start_time, end_time, '[)'::text)) "
                                + "WHERE ((status)::text = ANY ((ARRAY['CONFIRMED'::character varying, "
                                + "'CHECKED_IN'::character varying])::text[]))",
                        "CREATE INDEX reservation_seat_start_idx ON public.reservation USING btree (seat_id, start_time)",
                        "CREATE INDEX reservation_user_no_overlap ON public.reservation USING gist "
                                + "(user_id, tstzrange(start_time, end_time, '[)'::text)) "
                                + "WHERE ((status)::text = ANY ((ARRAY['CONFIRMED'::character varying, "
                                + "'CHECKED_IN'::character varying])::text[]))",
                        "CREATE INDEX reservation_user_start_idx ON public.reservation USING btree (user_id, start_time)");
    }

    @Test
    void hasTheTriggersThatGuardItsHistory() {
        assertThat(jdbc.queryForList("""
                        SELECT tgname FROM pg_trigger
                        WHERE tgrelid = 'reservation'::regclass AND NOT tgisinternal
                        ORDER BY tgname
                        """, String.class))
                .containsExactly("reservation_status_transition_allowed", "reservation_user_and_seat_immutable");
    }

    @Test
    void theVersionStartsAtZero() {
        Map<String, String> row = row(studentA, seatA1, "10:00:00", "12:00:00", CONFIRMED);
        row.remove("version");

        long id = insert(row);

        assertThat(jdbc.queryForObject("SELECT version FROM reservation WHERE id = ?", Long.class, id)).isZero();
    }

    // ---- Required columns, values and references ----

    @ParameterizedTest
    @ValueSource(strings = {"user_id", "seat_id", "start_time", "end_time", "status", "created_at", "updated_at", "version"})
    void rejectsNullInEveryRequiredColumn(String column) {
        Map<String, String> row = row(studentA, seatA1, "10:00:00", "12:00:00", CONFIRMED);
        row.put(column, "NULL");

        var error = assertRejected(() -> insert(row), NOT_NULL_VIOLATION);

        assertThat(error.column()).isEqualTo(column);
    }

    @ParameterizedTest
    @EnumSource(ReservationStatus.class)
    void acceptsAConsistentReservationInEveryStatus(ReservationStatus status) {
        long id = insert(row(studentA, seatA1, "10:00:00", "12:00:00", status));

        assertThat(statusOf(id)).isEqualTo(status.name());
    }

    @ParameterizedTest
    @ValueSource(strings = {"PENDING", "ACTIVE", "confirmed", "Checked_In", "CHECKED-IN", "NOSHOW", "", " CONFIRMED"})
    void rejectsUnknownStatuses(String status) {
        Map<String, String> row = row(studentA, seatA1, "10:00:00", "12:00:00", CONFIRMED);
        row.put("status", "'" + status + "'");

        var error = assertRejected(() -> insert(row), CHECK_VIOLATION);

        assertThat(error.constraint()).isEqualTo("reservation_status_valid");
    }

    /** Checked before any range is built, so even an inverted interval fails on the CHECK, not in tstzrange(). */
    @ParameterizedTest(name = "{0} from {1} to {2}")
    @CsvSource({
            "CONFIRMED, 10:00:00, 10:00:00",
            "CONFIRMED, 10:00:00, 09:59:59.999999",
            "CONFIRMED, 12:00:00, 10:00:00",
            "NO_SHOW,   12:00:00, 10:00:00"})
    void rejectsAnEndThatIsNotAfterItsStart(ReservationStatus status, String start, String end) {
        var error = assertRejected(() -> insert(row(studentA, seatA1, start, end, status)), CHECK_VIOLATION);

        assertThat(error.constraint()).isEqualTo("reservation_end_after_start");
    }

    @Test
    void rejectsAReservationForAnAccountThatDoesNotExist() {
        var error = assertRejected(() -> reserve(Long.MAX_VALUE, seatA1, "10:00:00", "12:00:00"), FOREIGN_KEY_VIOLATION);

        assertThat(error.constraint()).isEqualTo("reservation_user_fk");
    }

    @Test
    void rejectsAReservationForASeatThatDoesNotExist() {
        var error = assertRejected(() -> reserve(studentA, Long.MAX_VALUE, "10:00:00", "12:00:00"), FOREIGN_KEY_VIOLATION);

        assertThat(error.constraint()).isEqualTo("reservation_seat_fk");
    }

    @Test
    void rejectsACancellationByAnAccountThatDoesNotExist() {
        Map<String, String> row = row(studentA, seatA1, "10:00:00", "12:00:00", CANCELLED);
        row.put("cancelled_by", Long.toString(Long.MAX_VALUE));

        var error = assertRejected(() -> insert(row), FOREIGN_KEY_VIOLATION);

        assertThat(error.constraint()).isEqualTo("reservation_cancelled_by_fk");
    }

    // ---- History: nothing it refers to can be deleted ----

    @ParameterizedTest
    @EnumSource(ReservationStatus.class)
    void anAccountWithReservationsCannotBeDeletedNotEvenWithHistoryOnly(ReservationStatus status) {
        reserve(studentA, seatA1, "10:00:00", "12:00:00", status);

        var error = assertRejected(() -> jdbc.update("DELETE FROM app_user WHERE id = ?", studentA), RESTRICT_VIOLATION);

        assertThat(error.constraint()).isEqualTo("reservation_user_fk");
    }

    @ParameterizedTest
    @EnumSource(ReservationStatus.class)
    void aSeatWithReservationsCannotBeDeletedNotEvenWithHistoryOnly(ReservationStatus status) {
        reserve(studentA, seatA1, "10:00:00", "12:00:00", status);

        var error = assertRejected(() -> jdbc.update("DELETE FROM seat WHERE id = ?", seatA1), RESTRICT_VIOLATION);

        assertThat(error.constraint()).isEqualTo("reservation_seat_fk");
    }

    @Test
    void whoeverCancelledAReservationCannotBeDeleted() {
        Map<String, String> row = row(studentA, seatA1, "10:00:00", "12:00:00", CANCELLED);
        row.put("cancelled_by", Long.toString(admin));
        insert(row);

        var error = assertRejected(() -> jdbc.update("DELETE FROM app_user WHERE id = ?", admin), RESTRICT_VIOLATION);

        assertThat(error.constraint()).isEqualTo("reservation_cancelled_by_fk");
    }

    @Test
    void retiringASeatKeepsItsReservations() {
        reserve(studentA, seatA1, "10:00:00", "12:00:00", COMPLETED);
        reserve(studentB, seatA1, "13:00:00", "14:00:00", CANCELLED);

        jdbc.update("UPDATE seat SET active = FALSE, version = version + 1 WHERE id = ?", seatA1);

        assertThat(jdbc.queryForList("SELECT status FROM reservation WHERE seat_id = ? ORDER BY start_time", String.class, seatA1))
                .containsExactly("COMPLETED", "CANCELLED");
    }

    // ---- Status and the check-in and cancellation columns agree ----

    @ParameterizedTest(name = "{0} with a check-in time: {1}")
    @CsvSource({"CONFIRMED, true", "CHECKED_IN, false", "COMPLETED, false", "CANCELLED, true", "NO_SHOW, true"})
    void aCheckInTimeExistsExactlyForCheckedInAndCompletedReservations(ReservationStatus status, boolean withCheckIn) {
        Map<String, String> row = row(studentA, seatA1, "10:00:00", "12:00:00", status);
        row.put("checked_in_at", withCheckIn ? "TIMESTAMPTZ '2026-11-20 09:58:00+00'" : "NULL");

        var error = assertRejected(() -> insert(row), CHECK_VIOLATION);

        assertThat(error.constraint()).isEqualTo("reservation_checked_in_at_matches_status");
    }

    @ParameterizedTest(name = "{0} with a cancellation time: {1}")
    @CsvSource({"CONFIRMED, true", "CHECKED_IN, true", "COMPLETED, true", "CANCELLED, false", "NO_SHOW, true"})
    void aCancellationTimeExistsExactlyForCancelledReservations(ReservationStatus status, boolean withCancellation) {
        Map<String, String> row = row(studentA, seatA1, "10:00:00", "12:00:00", status);
        row.put("cancelled_at", withCancellation ? "TIMESTAMPTZ '2026-11-19 18:00:00+00'" : "NULL");

        var error = assertRejected(() -> insert(row), CHECK_VIOLATION);

        assertThat(error.constraint()).isEqualTo("reservation_cancelled_at_matches_status");
    }

    @ParameterizedTest(name = "{0} with {1}")
    @CsvSource({
            "CONFIRMED,  cancelled_by", "CONFIRMED,  cancellation_reason",
            "CHECKED_IN, cancelled_by", "CHECKED_IN, cancellation_reason",
            "COMPLETED,  cancelled_by", "COMPLETED,  cancellation_reason",
            "NO_SHOW,    cancelled_by", "NO_SHOW,    cancellation_reason"})
    void whoCancelledAndWhyExistOnlyOnCancelledReservations(ReservationStatus status, String column) {
        Map<String, String> row = row(studentA, seatA1, "10:00:00", "12:00:00", status);
        row.put(column, column.equals("cancelled_by") ? Long.toString(admin) : "'changed plans'");

        var error = assertRejected(() -> insert(row), CHECK_VIOLATION);

        assertThat(error.constraint()).isEqualTo("reservation_cancellation_only_when_cancelled");
    }

    @Test
    void aCancelledReservationNeedsNeitherACancellerNorAReason() {
        long withoutDetails = insert(row(studentA, seatA1, "10:00:00", "12:00:00", CANCELLED));
        Map<String, String> withDetails = row(studentA, seatA1, "10:00:00", "12:00:00", CANCELLED);
        withDetails.put("cancelled_by", Long.toString(admin));
        withDetails.put("cancellation_reason", "'Room closed for cleaning'");
        long withBoth = insert(withDetails);

        assertThat(jdbc.queryForList("SELECT cancelled_by FROM reservation WHERE id IN (?, ?) ORDER BY id", Long.class,
                withoutDetails, withBoth)).containsExactly(null, admin);
    }

    @ParameterizedTest
    @ValueSource(strings = {"''", "'   '", "E'\\t\\n'"})
    void rejectsABlankCancellationReason(String reason) {
        Map<String, String> row = row(studentA, seatA1, "10:00:00", "12:00:00", CANCELLED);
        row.put("cancellation_reason", reason);

        var error = assertRejected(() -> insert(row), CHECK_VIOLATION);

        assertThat(error.constraint()).isEqualTo("reservation_cancellation_reason_not_blank");
    }

    @Test
    void rejectsAnUpdateTimeBeforeTheCreationTime() {
        Map<String, String> row = row(studentA, seatA1, "10:00:00", "12:00:00", CONFIRMED);
        row.put("updated_at", "TIMESTAMPTZ '2026-11-10 15:29:59.999999+00'");

        var error = assertRejected(() -> insert(row), CHECK_VIOLATION);

        assertThat(error.constraint()).isEqualTo("reservation_updated_not_before_created");
    }

    // ---- One seat: no two active reservations overlap ----

    @Test
    void aReservationEndingAt11AndOneStartingAt11DoNotConflict() {
        reserve(studentA, seatA1, "10:00:00", "11:00:00");
        reserve(studentB, seatA1, "11:00:00", "12:00:00");

        assertThat(activeOn(seatA1)).isEqualTo(2);
    }

    @Test
    void reservationsFrom10To12AndFrom11To13Conflict() {
        reserve(studentA, seatA1, "10:00:00", "12:00:00");

        var error = assertRejected(() -> reserve(studentB, seatA1, "11:00:00", "13:00:00"), EXCLUSION_VIOLATION);

        assertThat(error.constraint()).isEqualTo("reservation_seat_no_overlap");
    }

    @ParameterizedTest(name = "{0}: {1} to {2}")
    @CsvSource(delimiter = '|', value = {
            "the same interval                       | 10:00:00        | 12:00:00",
            "overlapping its end                     | 11:00:00        | 13:00:00",
            "overlapping its start                   | 09:00:00        | 11:00:00",
            "inside it                               | 10:30:00        | 11:30:00",
            "around it                               | 09:00:00        | 13:00:00",
            "starting with it, ending sooner         | 10:00:00        | 10:30:00",
            "sharing only its first microsecond      | 09:00:00        | 10:00:00.000001",
            "sharing only its last microsecond       | 11:59:59.999999 | 13:00:00"})
    void anOverlappingReservationOfTheSameSeatIsRejected(String description, String start, String end) {
        reserve(studentA, seatA1, "10:00:00", "12:00:00");

        var error = assertRejected(() -> reserve(studentB, seatA1, start, end), EXCLUSION_VIOLATION);

        assertThat(error.constraint()).isEqualTo("reservation_seat_no_overlap");
    }

    @ParameterizedTest(name = "{0}: {1} to {2}")
    @CsvSource(delimiter = '|', value = {
            "right after it   | 12:00:00 | 13:00:00",
            "right before it  | 09:00:00 | 10:00:00",
            "later that day   | 14:00:00 | 15:30:00",
            "earlier that day | 07:00:00 | 08:00:00"})
    void aReservationOfTheSameSeatThatDoesNotOverlapIsAccepted(String description, String start, String end) {
        reserve(studentA, seatA1, "10:00:00", "12:00:00");

        reserve(studentB, seatA1, start, end);

        assertThat(activeOn(seatA1)).isEqualTo(2);
    }

    @Test
    void differentSeatsCanBeReservedByDifferentStudentsForTheSameTime() {
        reserve(studentA, seatA1, "10:00:00", "12:00:00");
        reserve(studentB, seatA2, "10:00:00", "12:00:00");

        assertThat(activeOn(seatA1) + activeOn(seatA2)).isEqualTo(2);
    }

    @Test
    void anUpdateIsCheckedExactlyLikeAnInsert() {
        reserve(studentA, seatA1, "10:00:00", "11:00:00");
        long later = reserve(studentB, seatA1, "11:00:00", "12:00:00");

        var error = assertRejected(() -> jdbc.update(
                "UPDATE reservation SET start_time = " + at("10:30:00") + ", version = version + 1 WHERE id = ?", later),
                EXCLUSION_VIOLATION);

        assertThat(error.constraint()).isEqualTo("reservation_seat_no_overlap");
    }

    // ---- One student: no two active reservations overlap, on any seats ----

    @ParameterizedTest(name = "{0}: {1} to {2}")
    @CsvSource(delimiter = '|', value = {
            "the same interval    | 10:00:00        | 12:00:00",
            "overlapping its end  | 11:00:00        | 13:00:00",
            "overlapping its start| 09:00:00        | 11:00:00",
            "inside it            | 10:30:00        | 11:30:00",
            "around it            | 09:00:00        | 13:00:00",
            "its last microsecond | 11:59:59.999999 | 13:00:00"})
    void aStudentCannotHoldOverlappingReservationsOnDifferentSeats(String description, String start, String end) {
        reserve(studentA, seatA1, "10:00:00", "12:00:00");

        var error = assertRejected(() -> reserve(studentA, seatA2, start, end), EXCLUSION_VIOLATION);

        assertThat(error.constraint()).isEqualTo("reservation_user_no_overlap");
    }

    @Test
    void aStudentCanHoldBackToBackReservationsOnDifferentSeats() {
        reserve(studentA, seatA1, "10:00:00", "12:00:00");
        reserve(studentA, seatA2, "12:00:00", "13:00:00");
        reserve(studentA, seatA2, "09:00:00", "10:00:00");

        assertThat(jdbc.queryForObject("SELECT count(*) FROM reservation WHERE user_id = ?", Integer.class, studentA))
                .isEqualTo(3);
    }

    @Test
    void theSameStudentReservingTheSameSeatTwiceBreaksTheSeatsConstraintFirst() {
        // Both constraints are broken. PostgreSQL checks the seat's first (its index is older), so the
        // answer is SEAT_ALREADY_RESERVED; DatabaseErrorTranslator documents this.
        reserve(studentA, seatA1, "10:00:00", "12:00:00");

        var error = assertRejected(() -> reserve(studentA, seatA1, "11:00:00", "13:00:00"), EXCLUSION_VIOLATION);

        assertThat(error.constraint()).isEqualTo("reservation_seat_no_overlap");
    }

    // ---- Only active reservations block ----

    @ParameterizedTest(name = "an existing {0} reservation blocks its seat: {1}")
    @CsvSource({"CONFIRMED, true", "CHECKED_IN, true", "COMPLETED, false", "CANCELLED, false", "NO_SHOW, false"})
    void onlyAnActiveReservationBlocksItsSeat(ReservationStatus existing, boolean blocks) {
        reserve(studentA, seatA1, "10:00:00", "12:00:00", existing);

        if (blocks) {
            var error = assertRejected(() -> reserve(studentB, seatA1, "10:30:00", "11:30:00"), EXCLUSION_VIOLATION);
            assertThat(error.constraint()).isEqualTo("reservation_seat_no_overlap");
        } else {
            reserve(studentB, seatA1, "10:30:00", "11:30:00");
            assertThat(activeOn(seatA1)).isEqualTo(1);
        }
    }

    @ParameterizedTest(name = "an existing {0} reservation blocks its student: {1}")
    @CsvSource({"CONFIRMED, true", "CHECKED_IN, true", "COMPLETED, false", "CANCELLED, false", "NO_SHOW, false"})
    void onlyAnActiveReservationBlocksItsStudent(ReservationStatus existing, boolean blocks) {
        reserve(studentA, seatA1, "10:00:00", "12:00:00", existing);

        if (blocks) {
            var error = assertRejected(() -> reserve(studentA, seatA2, "10:30:00", "11:30:00"), EXCLUSION_VIOLATION);
            assertThat(error.constraint()).isEqualTo("reservation_user_no_overlap");
        } else {
            reserve(studentA, seatA2, "10:30:00", "11:30:00");
            assertThat(activeOn(seatA2)).isEqualTo(1);
        }
    }

    @Test
    void aRowThatIsNotActiveIsNeverConstrainedItself() {
        // History may overlap anything, for example a reservation cancelled and then rebooked by
        // someone else, or rows imported from another system.
        reserve(studentA, seatA1, "10:00:00", "12:00:00");
        reserve(studentB, seatA1, "10:00:00", "12:00:00", COMPLETED);
        reserve(studentA, seatA2, "11:00:00", "13:00:00", CANCELLED);
        reserve(studentA, seatA1, "10:30:00", "11:00:00", NO_SHOW);

        assertThat(jdbc.queryForObject("SELECT count(*) FROM reservation WHERE user_id IN (?, ?)", Integer.class,
                studentA, studentB)).isEqualTo(4);
    }

    @Test
    void cancellingAReservationFreesItsIntervalAtOnceAndKeepsItAsHistory() {
        long cancelled = reserve(studentA, seatA1, "10:00:00", "12:00:00");
        changeStatus(cancelled, CANCELLED);

        long rebooked = reserve(studentB, seatA1, "10:00:00", "12:00:00");
        long ownerElsewhere = reserve(studentA, seatA2, "10:00:00", "12:00:00");

        assertThat(jdbc.queryForList("SELECT id || ' ' || status FROM reservation WHERE user_id IN (?, ?) ORDER BY id",
                String.class, studentA, studentB))
                .containsExactly(cancelled + " CANCELLED", rebooked + " CONFIRMED", ownerElsewhere + " CONFIRMED");
    }

    @Test
    void aNoShowFreesWhatIsLeftOfItsIntervalForAnyone() {
        long noShow = reserve(studentA, seatA1, "10:00:00", "12:00:00");
        changeStatus(noShow, NO_SHOW);

        reserve(studentB, seatA1, "10:15:00", "12:00:00");
        reserve(studentA, seatA2, "10:30:00", "12:00:00");

        assertThat(statusOf(noShow)).isEqualTo("NO_SHOW");
        assertThat(activeOn(seatA1) + activeOn(seatA2)).isEqualTo(2);
    }

    @Test
    void aCheckedInReservationKeepsBlockingItsSeat() {
        long checkedIn = reserve(studentA, seatA1, "10:00:00", "12:00:00");
        changeStatus(checkedIn, CHECKED_IN);

        var error = assertRejected(() -> reserve(studentB, seatA1, "11:00:00", "13:00:00"), EXCLUSION_VIOLATION);

        assertThat(error.constraint()).isEqualTo("reservation_seat_no_overlap");
    }

    @Test
    void aCheckedInReservationKeepsBlockingItsStudent() {
        long checkedIn = reserve(studentA, seatA1, "10:00:00", "12:00:00");
        changeStatus(checkedIn, CHECKED_IN);

        var error = assertRejected(() -> reserve(studentA, seatA2, "11:00:00", "13:00:00"), EXCLUSION_VIOLATION);

        assertThat(error.constraint()).isEqualTo("reservation_user_no_overlap");
    }

    @Test
    void aCompletedReservationBlocksNothing() {
        long completed = reserve(studentA, seatA1, "10:00:00", "12:00:00");
        changeStatus(completed, CHECKED_IN);
        changeStatus(completed, COMPLETED);

        reserve(studentB, seatA1, "11:00:00", "13:00:00");
        reserve(studentA, seatA2, "11:00:00", "13:00:00");

        assertThat(activeOn(seatA1) + activeOn(seatA2)).isEqualTo(2);
    }

    // ---- The lifecycle, enforced by the database ----

    /**
     * All 20 changes from one status to another: the trigger allows exactly those that
     * {@link ReservationStatus#canChangeTo} allows, so the Java lifecycle and the database's agree.
     */
    @ParameterizedTest(name = "{0} -> {1}")
    @MethodSource("statusChanges")
    void theDatabaseAllowsExactlyTheStatusChangesOfTheLifecycle(ReservationStatus from, ReservationStatus to) {
        long id = reserve(studentA, seatA1, "10:00:00", "12:00:00", from);

        if (from.canChangeTo(to)) {
            assertThat(changeStatus(id, to)).isEqualTo(1);
            assertThat(statusOf(id)).isEqualTo(to.name());
        } else {
            var error = assertRejected(() -> changeStatus(id, to), INTEGRITY_CONSTRAINT_VIOLATION);
            assertThat(error.constraint()).isEqualTo("reservation_status_transition_allowed");
        }
    }

    static Stream<Arguments> statusChanges() {
        return Stream.of(ReservationStatus.values())
                .flatMap(from -> Stream.of(ReservationStatus.values()).filter(to -> to != from).map(to -> Arguments.of(from, to)));
    }

    @ParameterizedTest
    @EnumSource(ReservationStatus.class)
    void anUpdateThatKeepsTheStatusIsNoStatusChange(ReservationStatus status) {
        long id = reserve(studentA, seatA1, "10:00:00", "12:00:00", status);

        int updated = jdbc.update("UPDATE reservation SET status = status, version = version + 1 WHERE id = ?", id);

        assertThat(updated).isEqualTo(1);
    }

    @Test
    void aReservationCannotMoveToAnotherSeat() {
        long id = reserve(studentA, seatA1, "10:00:00", "12:00:00");

        var error = assertRejected(() -> jdbc.update("UPDATE reservation SET seat_id = ? WHERE id = ?", seatA2, id),
                INTEGRITY_CONSTRAINT_VIOLATION);

        assertThat(error.constraint()).isEqualTo("reservation_user_and_seat_immutable");
    }

    @Test
    void aReservationCannotBeHandedToAnotherStudent() {
        long id = reserve(studentA, seatA1, "10:00:00", "12:00:00");

        var error = assertRejected(() -> jdbc.update("UPDATE reservation SET user_id = ? WHERE id = ?", studentB, id),
                INTEGRITY_CONSTRAINT_VIOLATION);

        assertThat(error.constraint()).isEqualTo("reservation_user_and_seat_immutable");
    }

    @Test
    void aReservationCanStillChangeInPlace() {
        long id = reserve(studentA, seatA1, "10:00:00", "12:00:00");

        int updated = jdbc.update("""
                UPDATE reservation
                SET user_id = user_id, seat_id = seat_id, end_time = end_time + INTERVAL '30 minutes', version = version + 1
                WHERE id = ?
                """, id);

        assertThat(updated).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT to_char(end_time AT TIME ZONE 'UTC', 'HH24:MI') FROM reservation WHERE id = ?",
                String.class, id)).isEqualTo("12:30");
    }

    // ---- Helpers ----

    private List<String> columnsOf(String table) {
        return jdbc.query("""
                SELECT column_name, data_type, character_maximum_length, is_nullable, column_default,
                       identity_generation
                FROM information_schema.columns
                WHERE table_schema = current_schema() AND table_name = ?
                ORDER BY ordinal_position
                """,
                (row, rowNumber) -> String.join(" | ",
                        row.getString("column_name"),
                        row.getString("data_type"),
                        String.valueOf(row.getObject("character_maximum_length")),
                        "nullable=" + row.getString("is_nullable"),
                        "default=" + row.getString("column_default"),
                        "identity=" + row.getString("identity_generation")),
                table);
    }

    /** A confirmed reservation on 2026-11-20 from {@code start} to {@code end} (UTC). */
    private long reserve(long userId, long seatId, String start, String end) {
        return reserve(userId, seatId, start, end, CONFIRMED);
    }

    private long reserve(long userId, long seatId, String start, String end, ReservationStatus status) {
        return insert(row(userId, seatId, start, end, status));
    }

    private long insert(Map<String, String> literals) {
        return jdbc.queryForObject("INSERT INTO reservation (" + String.join(", ", literals.keySet()) + ") "
                + "VALUES (" + String.join(", ", literals.values()) + ") RETURNING id", Long.class);
    }

    /** Changes the status, and the check-in and cancellation columns with it, as the lifecycle would. */
    private int changeStatus(long id, ReservationStatus to) {
        String assignments = statusColumns(to).entrySet().stream()
                .map(column -> column.getKey() + " = " + column.getValue())
                .collect(Collectors.joining(", "));
        return jdbc.update("UPDATE reservation SET " + assignments + ", version = version + 1 WHERE id = ?", id);
    }

    private String statusOf(long id) {
        return jdbc.queryForObject("SELECT status FROM reservation WHERE id = ?", String.class, id);
    }

    private int activeOn(long seatId) {
        return jdbc.queryForObject(
                "SELECT count(*) FROM reservation WHERE seat_id = ? AND status IN ('CONFIRMED', 'CHECKED_IN')",
                Integer.class, seatId);
    }

    /** Column name to SQL literal: a reservation in this status that satisfies every CHECK constraint. */
    private static Map<String, String> row(long userId, long seatId, String start, String end, ReservationStatus status) {
        Map<String, String> row = new LinkedHashMap<>();
        row.put("user_id", Long.toString(userId));
        row.put("seat_id", Long.toString(seatId));
        row.put("start_time", at(start));
        row.put("end_time", at(end));
        row.putAll(statusColumns(status));
        row.put("created_at", "TIMESTAMPTZ '2026-11-10 15:30:00+00'");
        row.put("updated_at", "TIMESTAMPTZ '2026-11-10 15:30:00+00'");
        row.put("version", "0");
        return row;
    }

    /** The status, with a check-in time for CHECKED_IN and COMPLETED and a cancellation time for CANCELLED. */
    private static Map<String, String> statusColumns(ReservationStatus status) {
        Map<String, String> columns = new LinkedHashMap<>();
        columns.put("status", "'" + status.name() + "'");
        columns.put("checked_in_at", status == CHECKED_IN || status == COMPLETED ? "TIMESTAMPTZ '2026-11-20 09:58:00+00'" : "NULL");
        columns.put("cancelled_at", status == CANCELLED ? "TIMESTAMPTZ '2026-11-19 18:00:00+00'" : "NULL");
        columns.put("cancelled_by", "NULL");
        columns.put("cancellation_reason", "NULL");
        return columns;
    }

    /** 2026-11-20 at this UTC time of day, as a SQL literal. */
    private static String at(String time) {
        return "TIMESTAMPTZ '2026-11-20 " + time + "+00'";
    }

    private long insertUser(String role) {
        return jdbc.queryForObject("""
                INSERT INTO app_user (email, password_hash, full_name, role, created_at, updated_at)
                VALUES (?, 'not-a-real-hash', 'Reservation Tester', ?, now(), now())
                RETURNING id
                """, Long.class, "reservation-table-" + SEQUENCE.incrementAndGet() + "@example.com", role);
    }

    private long insertRoom(String code) {
        return jdbc.queryForObject("""
                INSERT INTO room (code, name, floor, room_type, opens_at, closes_at, created_at, updated_at)
                VALUES (?, 'SQL Room', 1, 'QUIET', TIME '08:00', TIME '22:00', now(), now())
                RETURNING id
                """, Long.class, code);
    }

    private long insertSeat(long roomId, String label) {
        return jdbc.queryForObject(
                "INSERT INTO seat (room_id, label, created_at, updated_at) VALUES (?, ?, now(), now()) RETURNING id",
                Long.class, roomId, label);
    }
}

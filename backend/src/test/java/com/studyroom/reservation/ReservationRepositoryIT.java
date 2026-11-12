package com.studyroom.reservation;

import static com.studyroom.support.PostgresError.EXCLUSION_VIOLATION;
import static com.studyroom.support.TestClockConfiguration.START;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import com.studyroom.common.error.DatabaseErrorTranslator;
import com.studyroom.common.error.ErrorCode;
import com.studyroom.room.Room;
import com.studyroom.room.RoomType;
import com.studyroom.room.Seat;
import com.studyroom.support.MutableClock;
import com.studyroom.support.PostgresError;
import com.studyroom.support.PostgresJpaTest;
import com.studyroom.support.SqlStatementRecorder;
import com.studyroom.user.Role;
import com.studyroom.user.User;
import jakarta.persistence.EntityManager;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;
import org.hibernate.Hibernate;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * {@link ReservationRepository} and the {@link Reservation} mapping against real PostgreSQL.
 *
 * <p>Writes are flushed, so the SQL runs inside the test transaction (rolled back afterwards). The
 * persistence context is cleared before reads, so values come from the database.
 * {@code ReservationQueryPlansIT} shares this context and checks which index serves each query.
 */
@PostgresJpaTest
@Import(SqlStatementRecorder.Registration.class)
class ReservationRepositoryIT {

    private static final AtomicInteger SEQUENCE = new AtomicInteger();

    @Autowired
    private ReservationRepository reservations;

    @Autowired
    private EntityManager entityManager;

    @Autowired
    private MutableClock clock;

    @Autowired
    private DataSource dataSource;

    private JdbcTemplate jdbc;

    private User alice;
    private User bob;
    private User carol;
    private User admin;
    private Seat a1;
    private Seat a2;

    @BeforeEach
    void setUp() {
        clock.setInstant(START);
        jdbc = new JdbcTemplate(dataSource);
        alice = persist(new User(uniqueEmail("alice"), "hash", "Alice", Role.STUDENT));
        bob = persist(new User(uniqueEmail("bob"), "hash", "Bob", Role.STUDENT));
        carol = persist(new User(uniqueEmail("carol"), "hash", "Carol", Role.STUDENT));
        admin = persist(new User(uniqueEmail("admin"), "hash", "Admin", Role.ADMIN));
        Room room = persist(new Room("RES-R" + SEQUENCE.incrementAndGet(), "Repository Room", 1, RoomType.QUIET,
                LocalTime.of(8, 0), LocalTime.of(22, 0)));
        a1 = persist(new Seat(room, "A1", true, false));
        a2 = persist(new Seat(room, "A2", false, true));
        entityManager.flush();
    }

    // ---- The mapping ----

    @Test
    void savesAConfirmedReservationWithEveryColumn() {
        Reservation saved = reservations.saveAndFlush(new Reservation(alice, a1, at("10:00"), at("11:30")));

        Map<String, Object> row = jdbc.queryForMap("""
                SELECT user_id, seat_id, status, checked_in_at, cancelled_at, cancelled_by, cancellation_reason, version
                FROM reservation WHERE id = ?
                """, saved.getId());
        assertThat(row)
                .hasSize(8)
                .containsEntry("user_id", alice.getId())
                .containsEntry("seat_id", a1.getId())
                .containsEntry("status", "CONFIRMED")
                .containsEntry("version", 0L);
        assertThat(row).extractingByKeys("checked_in_at", "cancelled_at", "cancelled_by", "cancellation_reason")
                .containsOnlyNulls();
        assertThat(instants(saved.getId(), "start_time", "end_time", "created_at", "updated_at"))
                .containsExactly(at("10:00"), at("11:30"), START, START);
    }

    @Test
    void readsACancelledReservationBackColumnForColumn() {
        Long id = reservations.saveAndFlush(new Reservation(alice, a1, at("10:00"), at("11:30"))).getId();
        clock.advanceBy(Duration.ofMinutes(5));
        Reservation reservation = reservations.findById(id).orElseThrow();
        reservation.cancel(admin, "  Room closed for cleaning ", clock.instant());
        reservations.flush();
        entityManager.clear();

        Reservation found = reservations.findById(id).orElseThrow();

        assertThat(found.getUserId()).isEqualTo(alice.getId());
        assertThat(found.getSeatId()).isEqualTo(a1.getId());
        assertThat(found.getStartTime()).isEqualTo(at("10:00"));
        assertThat(found.getEndTime()).isEqualTo(at("11:30"));
        assertThat(found.getStatus()).isEqualTo(ReservationStatus.CANCELLED);
        assertThat(found.getCancelledById()).isEqualTo(admin.getId());
        assertThat(found.getCancellationReason()).isEqualTo("Room closed for cleaning");
        assertThat(found.getCancelledAt()).isEqualTo(START.plus(Duration.ofMinutes(5)));
        assertThat(found.getCheckedInAt()).isNull();
        assertThat(found.getVersion()).isEqualTo(1);
        assertThat(found.getCreatedAt()).isEqualTo(START);
        assertThat(found.getUpdatedAt()).isEqualTo(START.plus(Duration.ofMinutes(5)));
    }

    /**
     * The test JVM runs in America/New_York. On 2026-11-01 its clocks went back from 02:00 EDT to
     * 01:00 EST, so 01:30:00.123456 local time happened twice: at 05:30Z and at 06:30Z. A conversion
     * through local time anywhere between Java and PostgreSQL would merge or shift these instants.
     */
    @Test
    void instantsAreStoredAndReadBackExactlyEvenWhenLocalTimeRepeats() {
        ZoneId jvmZone = ZoneId.systemDefault();
        Instant firstOneThirty = Instant.parse("2026-11-01T05:30:00.123456Z");
        Instant secondOneThirty = Instant.parse("2026-11-01T06:30:00.123456Z");
        assertThat(jvmZone).isEqualTo(ZoneId.of("America/New_York"));
        assertThat(firstOneThirty.atZone(jvmZone).toLocalDateTime())
                .as("the same wall-clock time in the JVM's zone")
                .isEqualTo(secondOneThirty.atZone(jvmZone).toLocalDateTime());
        assertThat(jdbc.queryForObject("SHOW TimeZone", String.class))
                .as("the JDBC session runs in the JVM's zone, not UTC, so a conversion would show")
                .isEqualTo("America/New_York");

        Reservation reservation = new Reservation(alice, a1, firstOneThirty, secondOneThirty);
        Long id = reservations.saveAndFlush(reservation).getId();
        reservation.checkIn(Instant.parse("2026-11-01T05:29:59.999999999Z"));
        reservations.flush();
        entityManager.clear();

        Reservation found = reservations.findById(id).orElseThrow();
        assertThat(found.getStartTime()).isEqualTo(firstOneThirty);
        assertThat(found.getEndTime()).isEqualTo(secondOneThirty);
        assertThat(found.getCheckedInAt()).isEqualTo("2026-11-01T05:29:59.999999Z");
        assertThat(jdbc.queryForObject("""
                        SELECT to_char(start_time AT TIME ZONE 'UTC', 'YYYY-MM-DD HH24:MI:SS.US') || ' to '
                               || to_char(end_time AT TIME ZONE 'UTC', 'YYYY-MM-DD HH24:MI:SS.US') || ', '
                               || extract(epoch FROM end_time - start_time) || ' s'
                        FROM reservation WHERE id = ?
                        """, String.class, id))
                .as("PostgreSQL holds the same instants: an interval of exactly one hour")
                .isEqualTo("2026-11-01 05:30:00.123456 to 2026-11-01 06:30:00.123456, 3600.000000 s");
    }

    @Test
    void theUserAndTheSeatAreLoadedOnlyWhenNeeded() {
        Long id = reservations.saveAndFlush(new Reservation(alice, a1, at("10:00"), at("11:00"))).getId();
        entityManager.clear();

        List<String> statements = SqlStatementRecorder.record(() -> {
            Reservation found = reservations.findById(id).orElseThrow();
            assertThat(found.getUserId()).isEqualTo(alice.getId());
            assertThat(found.getSeatId()).isEqualTo(a1.getId());
            assertThat(Hibernate.isInitialized(found.getUser())).as("reading its id didn't load the account").isFalse();
            assertThat(Hibernate.isInitialized(found.getSeat())).as("reading its id didn't load the seat").isFalse();
        });

        assertThat(statements).singleElement().satisfies(sql -> assertThat(sql)
                .contains("from reservation")
                .doesNotContain("join"));
    }

    @Test
    void everyChangeIncrementsTheVersionAndTakesItsTimeFromTheApplicationClock() {
        Long id = reservations.saveAndFlush(new Reservation(alice, a1, at("10:00"), at("11:00"))).getId();

        clock.advanceBy(Duration.ofMinutes(1));
        reservations.findById(id).orElseThrow().checkIn(clock.instant());
        reservations.flush();
        assertThat(versionAndTimes(id)).isEqualTo("1 CHECKED_IN created=" + START + " updated=" + START.plusSeconds(60));

        clock.advanceBy(Duration.ofMinutes(1));
        reservations.findById(id).orElseThrow().complete();
        reservations.flush();
        assertThat(versionAndTimes(id)).isEqualTo("2 COMPLETED created=" + START + " updated=" + START.plusSeconds(120));
    }

    // ---- The database decides conflicts, not Java ----

    @Test
    void anOverlapOnOneSeatIsRefusedByPostgresqlThoughJavaAcceptsBothReservations() {
        reservations.saveAndFlush(new Reservation(alice, a1, at("10:00"), at("12:00")));
        Reservation overlapping = new Reservation(bob, a1, at("11:00"), at("13:00"));   // a valid object

        Throwable thrown = catchThrowable(() -> reservations.saveAndFlush(overlapping));

        assertThat(thrown).isInstanceOf(DataIntegrityViolationException.class);
        PostgresError error = PostgresError.of(thrown);
        assertThat(error.sqlState()).isEqualTo(EXCLUSION_VIOLATION);
        assertThat(error.constraint()).isEqualTo("reservation_seat_no_overlap");
        assertThat(new DatabaseErrorTranslator().translate(thrown).code()).isEqualTo(ErrorCode.SEAT_ALREADY_RESERVED);
    }

    @Test
    void anOverlapForOneStudentIsRefusedByPostgresqlThoughJavaAcceptsBothReservations() {
        reservations.saveAndFlush(new Reservation(alice, a1, at("10:00"), at("12:00")));
        Reservation overlapping = new Reservation(alice, a2, at("11:00"), at("13:00"));

        Throwable thrown = catchThrowable(() -> reservations.saveAndFlush(overlapping));

        assertThat(thrown).isInstanceOf(DataIntegrityViolationException.class);
        PostgresError error = PostgresError.of(thrown);
        assertThat(error.sqlState()).isEqualTo(EXCLUSION_VIOLATION);
        assertThat(error.constraint()).isEqualTo("reservation_user_no_overlap");
        assertThat(new DatabaseErrorTranslator().translate(thrown).code()).isEqualTo(ErrorCode.OVERLAPPING_RESERVATION);
    }

    @Test
    void cancellingThroughTheEntityFreesTheSlotForSomeoneElse() {
        Reservation first = reservations.saveAndFlush(new Reservation(alice, a1, at("10:00"), at("12:00")));
        first.cancel(alice, null, clock.instant());
        reservations.flush();

        Reservation rebooked = reservations.saveAndFlush(new Reservation(bob, a1, at("10:00"), at("12:00")));

        assertThat(jdbc.queryForList("SELECT status FROM reservation WHERE seat_id = ? ORDER BY id", String.class, a1.getId()))
                .as("the cancelled reservation stays as history")
                .containsExactly("CANCELLED", "CONFIRMED");
        assertThat(rebooked.getId()).isGreaterThan(first.getId());
    }

    // ---- Queries ----

    @Test
    void findAllOfUserListsEveryStatusNewestFirstPageByPage() {
        Reservation oldest = reserve(alice, a1, "2026-11-18T09:00:00Z", "2026-11-18T10:00:00Z", ReservationStatus.COMPLETED);
        Reservation noShow = reserve(alice, a1, "2026-11-19T09:00:00Z", "2026-11-19T10:00:00Z", ReservationStatus.NO_SHOW);
        Reservation cancelled = reserve(alice, a1, "2026-11-20T14:00:00Z", "2026-11-20T15:00:00Z", ReservationStatus.CANCELLED);
        Reservation sameStart = reserve(alice, a2, "2026-11-20T14:00:00Z", "2026-11-20T15:00:00Z", ReservationStatus.CONFIRMED);
        Reservation newest = reserve(alice, a1, "2026-11-21T09:00:00Z", "2026-11-21T10:00:00Z", ReservationStatus.CONFIRMED);
        reserve(bob, a2, "2026-11-22T09:00:00Z", "2026-11-22T10:00:00Z", ReservationStatus.CONFIRMED);
        entityManager.clear();

        Page<Reservation> first = reservations.findAllOfUser(alice.getId(), PageRequest.of(0, 3));
        Page<Reservation> second = reservations.findAllOfUser(alice.getId(), PageRequest.of(1, 3));

        assertThat(first.getContent()).extracting(Reservation::getId)
                .as("ties on the start time go to the higher id")
                .containsExactly(newest.getId(), sameStart.getId(), cancelled.getId());
        assertThat(second.getContent()).extracting(Reservation::getId).containsExactly(noShow.getId(), oldest.getId());
        assertThat(first.getTotalElements()).isEqualTo(5);
        assertThat(first.getTotalPages()).isEqualTo(2);
    }

    @Test
    void findHistoryOfUserListsWhatIsOverNewestFirst() {
        Instant now = Instant.parse("2026-11-20T12:00:00Z");
        Reservation endedYesterday = reserve(alice, a1, "2026-11-19T09:00:00Z", "2026-11-19T10:00:00Z", ReservationStatus.CONFIRMED);
        Reservation completed = reserve(alice, a1, "2026-11-20T08:00:00Z", "2026-11-20T09:00:00Z", ReservationStatus.COMPLETED);
        Reservation noShow = reserve(alice, a1, "2026-11-20T09:00:00Z", "2026-11-20T10:00:00Z", ReservationStatus.NO_SHOW);
        Reservation endsNow = reserve(alice, a1, "2026-11-20T10:00:00Z", "2026-11-20T12:00:00Z", ReservationStatus.CONFIRMED);
        reserve(alice, a1, "2026-11-20T12:00:00Z", "2026-11-20T13:00:00Z", ReservationStatus.CHECKED_IN);   // ongoing
        reserve(alice, a1, "2026-11-20T14:00:00Z", "2026-11-20T15:00:00Z", ReservationStatus.CONFIRMED);    // upcoming
        Reservation cancelledUpcoming = reserve(alice, a2, "2026-11-20T14:00:00Z", "2026-11-20T15:00:00Z", ReservationStatus.CANCELLED);
        reserve(bob, a2, "2026-11-19T09:00:00Z", "2026-11-19T10:00:00Z", ReservationStatus.COMPLETED);      // someone else's
        entityManager.clear();

        Page<Reservation> history = reservations.findHistoryOfUser(alice.getId(), now, PageRequest.of(0, 10));

        assertThat(history.getContent()).extracting(Reservation::getId).containsExactly(
                cancelledUpcoming.getId(), endsNow.getId(), noShow.getId(), completed.getId(), endedYesterday.getId());
        assertThat(history.getTotalElements()).isEqualTo(5);
    }

    @Test
    void findAllOfSeatListsEveryStatusNewestFirst() {
        Reservation morning = reserve(alice, a1, "2026-11-20T08:00:00Z", "2026-11-20T09:00:00Z", ReservationStatus.COMPLETED);
        Reservation cancelled = reserve(bob, a1, "2026-11-20T10:00:00Z", "2026-11-20T11:00:00Z", ReservationStatus.CANCELLED);
        Reservation rebooked = reserve(carol, a1, "2026-11-20T10:00:00Z", "2026-11-20T11:00:00Z", ReservationStatus.CONFIRMED);
        reserve(alice, a2, "2026-11-20T12:00:00Z", "2026-11-20T13:00:00Z", ReservationStatus.CONFIRMED);     // another seat
        entityManager.clear();

        Page<Reservation> page = reservations.findAllOfSeat(a1.getId(), PageRequest.of(0, 10));

        assertThat(page.getContent()).extracting(Reservation::getId)
                .containsExactly(rebooked.getId(), cancelled.getId(), morning.getId());
    }

    @Test
    void findAllWithStatusListsOnlyThatStatusEarliestFirst() {
        Reservation later = reserve(alice, a1, "2026-11-21T09:00:00Z", "2026-11-21T10:00:00Z", ReservationStatus.CANCELLED);
        Reservation earlier = reserve(bob, a2, "2026-11-20T09:00:00Z", "2026-11-20T10:00:00Z", ReservationStatus.CANCELLED);
        reserve(carol, a1, "2026-11-20T09:00:00Z", "2026-11-20T10:00:00Z", ReservationStatus.CONFIRMED);
        reserve(alice, a2, "2026-11-19T09:00:00Z", "2026-11-19T10:00:00Z", ReservationStatus.NO_SHOW);
        entityManager.clear();

        Page<Reservation> cancelled = reservations.findAllWithStatus(ReservationStatus.CANCELLED, PageRequest.of(0, 10));

        assertThat(cancelled.getContent()).extracting(Reservation::getId)
                .as("this context's other tests roll back, so only these two exist")
                .containsExactly(earlier.getId(), later.getId());
    }

    @Test
    void findActiveOnSeatOverlappingFindsOnlyActiveReservationsOfThatSeatThatShareAnInstant() {
        reserve(alice, a1, "2026-11-20T08:00:00Z", "2026-11-20T10:00:00Z", ReservationStatus.CONFIRMED);   // ends at 10:00
        Reservation checkedIn = reserve(bob, a1, "2026-11-20T10:00:00Z", "2026-11-20T10:30:00Z", ReservationStatus.CHECKED_IN);
        reserve(carol, a1, "2026-11-20T10:30:00Z", "2026-11-20T11:00:00Z", ReservationStatus.CANCELLED);
        Reservation confirmed = reserve(carol, a1, "2026-11-20T11:00:00Z", "2026-11-20T11:30:00Z", ReservationStatus.CONFIRMED);
        reserve(alice, a1, "2026-11-20T11:30:00Z", "2026-11-20T12:00:00Z", ReservationStatus.NO_SHOW);
        reserve(bob, a1, "2026-11-20T12:00:00Z", "2026-11-20T13:00:00Z", ReservationStatus.CONFIRMED);       // starts at 12:00
        reserve(admin, a2, "2026-11-20T10:00:00Z", "2026-11-20T12:00:00Z", ReservationStatus.CONFIRMED);     // another seat
        entityManager.clear();

        List<Reservation> overlapping = reservations.findActiveOnSeatOverlapping(a1.getId(), at("10:00"), at("12:00"));

        assertThat(overlapping).extracting(Reservation::getId).containsExactly(checkedIn.getId(), confirmed.getId());
    }

    @Test
    void findActiveOfUserOverlappingFindsTheUsersActiveReservationsOnAnySeat() {
        Reservation onA1 = reserve(bob, a1, "2026-11-20T10:00:00Z", "2026-11-20T10:30:00Z", ReservationStatus.CHECKED_IN);
        reserve(bob, a2, "2026-11-20T10:30:00Z", "2026-11-20T11:00:00Z", ReservationStatus.CANCELLED);
        reserve(bob, a2, "2026-11-20T09:00:00Z", "2026-11-20T10:00:00Z", ReservationStatus.COMPLETED);
        Reservation onA2 = reserve(bob, a2, "2026-11-20T12:00:00Z", "2026-11-20T13:00:00Z", ReservationStatus.CONFIRMED);
        reserve(bob, a1, "2026-11-20T13:00:00Z", "2026-11-20T14:00:00Z", ReservationStatus.CONFIRMED);       // starts later
        reserve(alice, a1, "2026-11-20T11:00:00Z", "2026-11-20T12:00:00Z", ReservationStatus.CONFIRMED);     // someone else
        entityManager.clear();

        List<Reservation> overlapping = reservations.findActiveOfUserOverlapping(bob.getId(), at("10:15"), at("12:30"));

        assertThat(overlapping).extracting(Reservation::getId).containsExactly(onA1.getId(), onA2.getId());
    }

    // ---- Helpers ----

    private <T> T persist(T entity) {
        entityManager.persist(entity);
        return entity;
    }

    /** A reservation brought to {@code status} through the lifecycle, saved and flushed. */
    private Reservation reserve(User user, Seat seat, String start, String end, ReservationStatus status) {
        Reservation reservation = new Reservation(user, seat, Instant.parse(start), Instant.parse(end));
        switch (status) {
            case CONFIRMED -> { }
            case CHECKED_IN -> reservation.checkIn(Instant.parse(start));
            case COMPLETED -> {
                reservation.checkIn(Instant.parse(start));
                reservation.complete();
            }
            case CANCELLED -> reservation.cancel(user, "changed plans", START);
            case NO_SHOW -> reservation.markNoShow();
        }
        return reservations.saveAndFlush(reservation);
    }

    /** 2026-11-20 at this UTC time. */
    private static Instant at(String time) {
        return Instant.parse("2026-11-20T" + time + ":00Z");
    }

    private List<Instant> instants(long id, String... columns) {
        return jdbc.queryForObject("SELECT " + String.join(", ", columns) + " FROM reservation WHERE id = ?",
                (row, rowNumber) -> {
                    List<Instant> values = new ArrayList<>();
                    for (String column : columns) {
                        values.add(row.getObject(column, OffsetDateTime.class).toInstant());
                    }
                    return values;
                }, id);
    }

    private String versionAndTimes(long id) {
        List<Instant> times = instants(id, "created_at", "updated_at");
        return jdbc.queryForObject("SELECT version || ' ' || status FROM reservation WHERE id = ?", String.class, id)
                + " created=" + times.get(0) + " updated=" + times.get(1);
    }

    private static String uniqueEmail(String name) {
        return name + "-res-" + SEQUENCE.incrementAndGet() + "@example.com";
    }
}

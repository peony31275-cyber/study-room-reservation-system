package com.studyroom.support;

import com.studyroom.reservation.BookingPolicy;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;
import org.springframework.boot.test.context.TestComponent;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Rooms, seats, time and reservations for the booking tests ({@link BookingApiTest}).
 * {@link #reset()} replaces every reservation, room and seat of the database with the catalog below,
 * committed, and sets the clock back to {@link TestClockConfiguration#START}, so each test starts
 * from the same state, whatever the previous one did. Accounts come from {@code TestUsers}.
 *
 * <p><strong>It deletes every reservation, seat, amenity and room first.</strong> Only the booking
 * tests' context, whose database no other kind of test shares, imports it.
 *
 * <pre>
 * code       opening hours  active  seats
 * BK-MAIN    08:00-22:00    yes     M1 to M8, and M9 (retired)
 * BK-SPARE   08:00-22:00    yes     S1 to S4
 * BK-NIGHT   00:00-23:30    yes     N1, N2: open through the night, for daylight-saving changes
 * BK-CLOSED  08:00-22:00    NO      C1, C2 (both active: only the room is closed)
 * BK-EMPTY   08:00-22:00    yes     E1 (retired): a room without a seat in service
 * </pre>
 *
 * <p>Times are built from the injected clock and the configured library time zone, never from fixed
 * dates: {@link #at(int, String)} is a wall-clock time so many days after the clock's local date.
 */
@TestComponent
public class BookingFixture {

    public static final String MAIN = "BK-MAIN";
    public static final String SPARE = "BK-SPARE";
    public static final String NIGHT = "BK-NIGHT";
    public static final String CLOSED = "BK-CLOSED";
    public static final String EMPTY = "BK-EMPTY";

    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;
    private final MutableClock clock;
    private final BookingPolicy policy;

    BookingFixture(JdbcTemplate jdbc, PlatformTransactionManager transactionManager, MutableClock clock, BookingPolicy policy) {
        this.jdbc = jdbc;
        this.transaction = new TransactionTemplate(transactionManager);
        this.clock = clock;
        this.policy = policy;
    }

    /** Replaces every reservation, room and seat with the catalog, and sets the clock to the start. */
    public Catalog reset() {
        clock.setInstant(TestClockConfiguration.START);
        // Before any change the tests make, so that no update is ever older than its row's creation.
        Instant created = TestClockConfiguration.START.minus(Duration.ofDays(30));
        return transaction.execute(status -> {
            jdbc.update("DELETE FROM reservation");
            jdbc.update("DELETE FROM seat");
            jdbc.update("DELETE FROM room_amenity");
            jdbc.update("DELETE FROM room");
            Map<String, Long> rooms = new LinkedHashMap<>();
            Map<String, Long> seats = new LinkedHashMap<>();
            room(MAIN, "08:00", "22:00", true, created, rooms, seats,
                    List.of("M1", "M2", "M3", "M4", "M5", "M6", "M7", "M8"), List.of("M9"));
            room(SPARE, "08:00", "22:00", true, created, rooms, seats, List.of("S1", "S2", "S3", "S4"), List.of());
            room(NIGHT, "00:00", "23:30", true, created, rooms, seats, List.of("N1", "N2"), List.of());
            room(CLOSED, "08:00", "22:00", false, created, rooms, seats, List.of("C1", "C2"), List.of());
            room(EMPTY, "08:00", "22:00", true, created, rooms, seats, List.of(), List.of("E1"));
            return new Catalog(rooms, seats);
        });
    }

    /**
     * Adds an active room with {@code seatCount} active seats labeled L1, L2 and so on, committed: for
     * tests that need more seats than the catalog has. It isn't in the catalog; the returned record
     * has its ids. {@link #reset()} deletes it with everything else.
     */
    public ExtraRoom addRoom(String code, String opensAt, String closesAt, int seatCount) {
        Instant created = TestClockConfiguration.START.minus(Duration.ofDays(30));
        List<String> labels = IntStream.rangeClosed(1, seatCount).mapToObj(number -> "L" + number).toList();
        return transaction.execute(status -> {
            Map<String, Long> rooms = new LinkedHashMap<>();
            Map<String, Long> seats = new LinkedHashMap<>();
            room(code, opensAt, closesAt, true, created, rooms, seats, labels, List.of());
            return new ExtraRoom(rooms.get(code), labels.stream().map(label -> seats.get(code + "/" + label)).toList());
        });
    }

    // ---- Time ----

    public MutableClock clock() {
        return clock;
    }

    public ZoneId zone() {
        return policy.timeZone();
    }

    public BookingPolicy policy() {
        return policy;
    }

    /** The clock's current date in the library's time zone. */
    public LocalDate today() {
        return clock.instant().atZone(zone()).toLocalDate();
    }

    /** The instant of a wall-clock time ({@code HH:mm}) in the library's zone, so many days after today. */
    public Instant at(int daysAhead, String localTime) {
        return today().plusDays(daysAhead).atTime(LocalTime.parse(localTime)).atZone(zone()).toInstant();
    }

    /** An instant as a client in the library would send it: ISO-8601 with the library's offset then. */
    public String iso(Instant instant) {
        return DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(instant.atZone(zone()).toOffsetDateTime());
    }

    // ---- Reservations, written directly ----

    /**
     * Inserts a reservation with plain SQL, as another writer would, bypassing the booking rules
     * (but not the database's): for history, statuses the API can't produce yet, and conflicts.
     * The status columns are filled as the table's checks require.
     *
     * @param status CONFIRMED, CHECKED_IN, COMPLETED, CANCELLED or NO_SHOW
     */
    public long insertReservation(long userId, long seatId, Instant start, Instant end, String status) {
        return insertReservation(userId, seatId, start, end, status, clock.instant());
    }

    /**
     * {@link #insertReservation(long, long, Instant, Instant, String)}, created (and last updated) at
     * {@code createdAt} instead of the clock's current time: for example later than a change the
     * test then makes, which the table's {@code updated_at >= created_at} check refuses.
     */
    public long insertReservation(long userId, long seatId, Instant start, Instant end, String status, Instant createdAt) {
        Instant created = createdAt.truncatedTo(ChronoUnit.MICROS);
        boolean checkedIn = status.equals("CHECKED_IN") || status.equals("COMPLETED");
        boolean cancelled = status.equals("CANCELLED");
        return jdbc.queryForObject("""
                INSERT INTO reservation (user_id, seat_id, start_time, end_time, status, checked_in_at, cancelled_at,
                                         cancelled_by, created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                RETURNING id
                """, Long.class, userId, seatId, utc(start), utc(end), status, checkedIn ? utc(start) : null,
                cancelled ? utc(created) : null, cancelled ? userId : null, utc(created), utc(created));
    }

    /**
     * Inserts {@code count} reservations of one student on one seat, back to back, each
     * {@code length} long, the last one ending at {@code lastEnd}, in one statement, the status columns
     * filled as {@link #insertReservation} fills them: a backlog for the lifecycle job.
     *
     * @return their ids, the earliest first
     */
    public List<Long> insertBackToBack(long userId, long seatId, Instant lastEnd, Duration length, int count, String status) {
        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        boolean checkedIn = status.equals("CHECKED_IN") || status.equals("COMPLETED");
        return jdbc.queryForList("""
                INSERT INTO reservation (user_id, seat_id, start_time, end_time, status, checked_in_at, created_at, updated_at)
                SELECT ?, ?, slot_end - ?::interval, slot_end, ?, CASE WHEN ? THEN slot_end - ?::interval END, ?, ?
                FROM (SELECT ?::timestamptz - (n * ?::interval) AS slot_end FROM generate_series(0, ? - 1) AS n) AS slots
                ORDER BY slot_end
                RETURNING id
                """, Long.class, userId, seatId, length.toString(), status, checkedIn, length.toString(), utc(now), utc(now),
                utc(lastEnd), length.toString(), count).stream().sorted().toList();
    }

    /** A reservation's row: status, times, version, the audit times and the cancellation columns. */
    public Map<String, Object> row(long reservationId) {
        return jdbc.queryForMap("""
                SELECT user_id, seat_id, start_time, end_time, status, checked_in_at, cancelled_at, cancelled_by,
                       cancellation_reason, version, created_at, updated_at
                FROM reservation WHERE id = ?
                """, reservationId);
    }

    /** The instant a timestamp column of {@link #row} holds. */
    public static Instant instant(Object timestamp) {
        return timestamp == null ? null : ((java.sql.Timestamp) timestamp).toInstant();
    }

    public int reservationCount() {
        return jdbc.queryForObject("SELECT count(*) FROM reservation", Integer.class);
    }

    /** How many confirmed or checked-in reservations the seat has, whatever their times. */
    public int activeReservationsOnSeat(long seatId) {
        return jdbc.queryForObject("SELECT count(*) FROM reservation WHERE seat_id = ? AND status IN ('CONFIRMED', 'CHECKED_IN')",
                Integer.class, seatId);
    }

    public static OffsetDateTime utc(Instant instant) {
        return instant == null ? null : instant.atOffset(ZoneOffset.UTC);
    }

    private void room(String code, String opensAt, String closesAt, boolean active, Instant created,
            Map<String, Long> rooms, Map<String, Long> seats, List<String> activeSeats, List<String> retiredSeats) {
        long roomId = jdbc.queryForObject("""
                INSERT INTO room (code, name, floor, room_type, opens_at, closes_at, active, created_at, updated_at)
                VALUES (?, ?, 1, 'QUIET', ?, ?, ?, ?, ?)
                RETURNING id
                """, Long.class, code, "Room " + code, LocalTime.parse(opensAt), LocalTime.parse(closesAt), active,
                utc(created), utc(created));
        rooms.put(code, roomId);
        for (String label : activeSeats) {
            seats.put(code + "/" + label, seat(roomId, label, true, created));
        }
        for (String label : retiredSeats) {
            seats.put(code + "/" + label, seat(roomId, label, false, created));
        }
    }

    private long seat(long roomId, String label, boolean active, Instant created) {
        int number = Integer.parseInt(label.replaceAll("\\D", ""));
        return jdbc.queryForObject("""
                INSERT INTO seat (room_id, label, has_power_outlet, near_window, active, created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                RETURNING id
                """, Long.class, roomId, label, number % 2 == 1, number <= 2, active, utc(created), utc(created));
    }

    /** A room added with {@link #addRoom}: its id, and its seats' ids in label order (L1 first). */
    public record ExtraRoom(long id, List<Long> seats) {

        public ExtraRoom {
            seats = List.copyOf(seats);
        }
    }

    /** The ids of the catalog's rooms by code, and of its seats by "code/label". */
    public record Catalog(Map<String, Long> rooms, Map<String, Long> seats) {

        public long room(String code) {
            return require(rooms.get(code), code);
        }

        public long seat(String roomCode, String label) {
            return require(seats.get(roomCode + "/" + label), roomCode + "/" + label);
        }

        private static long require(Long id, String name) {
            if (id == null) {
                throw new IllegalArgumentException("Not in the catalog: " + name);
            }
            return id;
        }
    }
}

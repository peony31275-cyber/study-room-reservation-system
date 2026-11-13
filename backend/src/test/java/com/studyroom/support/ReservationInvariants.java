package com.studyroom.support;

import static org.assertj.core.api.Assertions.assertThat;

import com.studyroom.common.error.BusinessRuleViolationException;
import com.studyroom.reservation.BookingPolicy;
import java.time.Instant;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * What the reservation table must guarantee whatever ran against it, checked after a race with
 * plain SQL and Java, independently of the application's own queries. Each check returns the rows
 * that break its rule, so that a failure names them; all must come back empty.
 *
 * <ul>
 *   <li>No two active reservations of one seat overlap, nor two of one user: what the exclusion
 *       constraints enforce, checked here by a self-join rather than trusted.</li>
 *   <li>No user holds more active reservations that haven't ended than the quota allows.</li>
 *   <li>No active reservation that hasn't ended sits on a retired seat or in an inactive room.</li>
 *   <li>Every active reservation that hasn't ended fits its room's opening hours, by
 *       {@link BookingPolicy#checkOpeningHours}, the rule bookings are checked with, in Java.</li>
 * </ul>
 */
public final class ReservationInvariants {

    private static final String ACTIVE = "('CONFIRMED', 'CHECKED_IN')";

    private final JdbcTemplate jdbc;
    private final BookingPolicy policy;

    public ReservationInvariants(JdbcTemplate jdbc, BookingPolicy policy) {
        this.jdbc = jdbc;
        this.policy = policy;
    }

    /** Asserts every rule at {@code now}. */
    public void assertHold(Instant now) {
        assertThat(overlapsOnASeat()).as("active reservations of one seat that overlap").isEmpty();
        assertThat(overlapsOfAUser()).as("active reservations of one user that overlap").isEmpty();
        assertThat(usersOverTheQuota(now)).as("users over the quota").isEmpty();
        assertThat(notEndedOutOfService(now)).as("reservations on a retired seat or in an inactive room").isEmpty();
        assertThat(notEndedOutsideOpeningHours(now)).as("reservations outside their room's opening hours").isEmpty();
    }

    public List<String> overlapsOnASeat() {
        return overlaps("seat_id");
    }

    public List<String> overlapsOfAUser() {
        return overlaps("user_id");
    }

    public List<String> usersOverTheQuota(Instant now) {
        return jdbc.queryForList("SELECT 'user ' || user_id || ': ' || count(*) FROM reservation WHERE status IN " + ACTIVE
                + " AND end_time > ? GROUP BY user_id HAVING count(*) > ?", String.class,
                BookingFixture.utc(now), policy.maxActiveReservations());
    }

    public List<String> notEndedOutOfService(Instant now) {
        return jdbc.queryForList("""
                SELECT 'reservation ' || r.id FROM reservation r
                JOIN seat s ON s.id = r.seat_id
                JOIN room m ON m.id = s.room_id
                WHERE r.status IN %s AND r.end_time > ? AND NOT (s.active AND m.active)
                """.formatted(ACTIVE), String.class, BookingFixture.utc(now));
    }

    public List<String> notEndedOutsideOpeningHours(Instant now) {
        return jdbc.query("""
                SELECT r.id, r.start_time, r.end_time, m.opens_at, m.closes_at FROM reservation r
                JOIN seat s ON s.id = r.seat_id
                JOIN room m ON m.id = s.room_id
                WHERE r.status IN %s AND r.end_time > ?
                """.formatted(ACTIVE), (row, number) -> {
                    Instant start = row.getObject("start_time", OffsetDateTime.class).toInstant();
                    Instant end = row.getObject("end_time", OffsetDateTime.class).toInstant();
                    try {
                        policy.checkOpeningHours(start, end, row.getObject("opens_at", LocalTime.class),
                                row.getObject("closes_at", LocalTime.class));
                        return null;
                    } catch (BusinessRuleViolationException outside) {
                        return "reservation " + row.getLong("id");
                    }
                }, BookingFixture.utc(now)).stream().filter(violation -> violation != null).toList();
    }

    private List<String> overlaps(String column) {
        return jdbc.queryForList("""
                SELECT a.id || ' and ' || b.id FROM reservation a
                JOIN reservation b ON a.%1$s = b.%1$s AND a.id < b.id
                WHERE a.status IN %2$s AND b.status IN %2$s
                  AND tstzrange(a.start_time, a.end_time, '[)') && tstzrange(b.start_time, b.end_time, '[)')
                """.formatted(column, ACTIVE), String.class);
    }
}

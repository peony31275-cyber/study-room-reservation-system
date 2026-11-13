package com.studyroom.reservation;

import static com.studyroom.support.BookingFixture.MAIN;
import static com.studyroom.support.BookingFixture.SPARE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.studyroom.room.ActiveReservations;
import com.studyroom.room.BookableSeats;
import com.studyroom.security.CurrentUser;
import com.studyroom.security.TokenService;
import com.studyroom.support.BookingApi;
import com.studyroom.support.BookingApiTest;
import com.studyroom.support.BookingFixture;
import com.studyroom.support.BookingFixture.Catalog;
import com.studyroom.support.SqlStatementRecorder;
import com.studyroom.user.Role;
import com.studyroom.user.TestUsers;
import com.studyroom.user.TestUsers.TestUser;
import com.studyroom.user.UserService;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.transaction.IllegalTransactionStateException;

/**
 * The SQL behind bookings and reservation lists, as Hibernate sends it ({@link SqlStatementRecorder}):
 * a booking's locks in exactly the documented order, with exactly the documented modes, before its
 * insert; and a fixed number of statements per list or lookup, however many reservations it holds,
 * with seats, rooms and owners fetched in the same query (no N+1).
 *
 * <p>The services are called directly on the test thread, so a recording holds exactly their
 * statements, without the per-request account lookup.
 */
@BookingApiTest
class ReservationStatementsIT {

    @LocalServerPort
    private int port;

    @Autowired
    private BookingFixture fixture;

    @Autowired
    private TestUsers testUsers;

    @Autowired
    private TokenService tokens;

    @Autowired
    private BookingService bookings;

    @Autowired
    private ReservationService reservations;

    @Autowired
    private ReservationAdministrationService administration;

    @Autowired
    private UserService users;

    @Autowired
    private BookableSeats bookableSeats;

    @Autowired
    private ActiveReservations activeReservations;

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
    }

    @AfterEach
    void clearSecurityContext() {
        SecurityContextHolder.clearContext();
    }

    // ---- A booking ----

    @Test
    void aBookingLocksTheStudentTheRoomAndTheSeatInThatOrderThenCountsThenInserts() {
        CreateReservationRequest request = new CreateReservationRequest(catalog.seat(MAIN, "M1"), offset(ten), offset(noon));

        // Native SQL keeps its text block's line breaks; Hibernate's own SQL is one line.
        List<String> statements = SqlStatementRecorder.record(() -> bookings.book(request, caller(student))).stream()
                .map(String::strip).toList();

        assertThat(statements).hasSize(5);
        assertThat(statements.get(0)).as("1. the student's row, exclusively; and, before its wait, every lock wait bounded")
                .startsWith("SELECT id, role, enabled FROM app_user")
                .contains("WHERE id = ? AND set_config('lock_timeout', ?, true) IS NOT NULL")
                .endsWith("FOR NO KEY UPDATE");
        assertThat(statements.get(1)).as("2. the room, shared with the room's other bookings")
                .startsWith("SELECT * FROM room").contains("AND active").endsWith("FOR SHARE");
        assertThat(statements.get(2)).as("3. the seat, exclusively")
                .startsWith("SELECT * FROM seat").contains("AND active").endsWith("FOR NO KEY UPDATE");
        assertThat(statements.get(3)).as("4. the quota, under those locks")
                .startsWith("SELECT count(*) FROM reservation").contains("tstzrange(:now, NULL, '[)')".replace(":now", "?"));
        assertThat(statements.get(4)).as("5. the insert: the exclusion constraints decide").startsWith("insert into reservation ");
    }

    @Test
    void aBookingThatBreaksARuleNeedingNoDataSendsNoStatementAtAll() {
        CreateReservationRequest offGrid = new CreateReservationRequest(catalog.seat(MAIN, "M1"),
                offset(ten.plusSeconds(600)), offset(noon));

        List<String> statements = SqlStatementRecorder.record(() -> {
            try {
                bookings.book(offGrid, caller(student));
            } catch (RuntimeException refused) {
                assertThat(refused).hasMessageContaining("grid");
            }
        });

        assertThat(statements).isEmpty();
    }

    @Test
    void theLocksAndTheDeactivationCheckRefuseToRunOutsideATransaction() {
        // Outside a transaction a row lock would be released the moment it was taken.
        assertThatThrownBy(() -> users.lockAccount(student.id())).isInstanceOf(IllegalTransactionStateException.class);
        assertThatThrownBy(() -> bookableSeats.lockForBooking(catalog.seat(MAIN, "M1")))
                .isInstanceOf(IllegalTransactionStateException.class);
        assertThatThrownBy(() -> activeReservations.existForRoom(catalog.room(MAIN), ten))
                .isInstanceOf(IllegalTransactionStateException.class);
    }

    // ---- Lists and lookups ----

    @ParameterizedTest(name = "{0} per page")
    @ValueSource(ints = {1, 3, 10})
    void aPageOfOwnReservationsIsOneQueryWithItsSeatsAndRoomsPlusItsTotal(int size) {
        bookThree();

        List<String> statements = SqlStatementRecorder.record(() -> reservations.listOwn(caller(student),
                ReservationSearchCriteria.of(null, null, null, null, null, null), 0, size,
                ReservationSort.parse(ReservationSort.DEFAULT)));

        // A full first page can't show its total, so a count follows; a page with room to spare shows it.
        assertThat(statements).hasSize(size <= 3 ? 2 : 1);
        assertThat(statements.getFirst()).as("the page, with seats and rooms joined in")
                .contains("from reservation ", "join seat ", "join room ", "user_id=?", "order by ")
                .doesNotContain("app_user");
        if (size <= 3) {
            assertThat(statements.get(1)).as("the total").startsWith("select count(").doesNotContain("join room ");
        }
    }

    @Test
    void theAdministratorsSearchReadsThePagesOwnersInOneQueryWithoutTheirAccounts() {
        bookThree();
        SecurityContextHolder.getContext().setAuthentication(UsernamePasswordAuthenticationToken.authenticated(
                "admin", null, List.of(new SimpleGrantedAuthority("ROLE_ADMIN"))));

        List<String> statements = SqlStatementRecorder.record(() -> administration.search(
                ReservationSearchCriteria.of(null, catalog.room(MAIN), null, null, null, null), 0, 50,
                ReservationSort.parse(ReservationSort.DEFAULT)));

        assertThat(statements).hasSize(2);
        assertThat(statements.get(0)).as("the page, with seats and rooms, filtered on the room's seats in SQL")
                .contains("from reservation ", "join seat ", "join room ", "seat_id in (", "select s2_0.id from seat s2_0 where s2_0.room_id=?")
                .doesNotContain("app_user");
        assertThat(statements.get(1)).as("the page's owners: id, name and email only")
                .contains("from app_user ", " in (").doesNotContain("password_hash");
    }

    @Test
    void oneReservationIsOneQueryAndACancellationAddsOneVersionCheckedUpdate() {
        long id = api.booked(student, catalog.seat(MAIN, "M1"), ten, noon);

        List<String> read = SqlStatementRecorder.record(() -> reservations.getOwn(id, caller(student)));
        List<String> cancel = SqlStatementRecorder.record(() -> reservations.cancelOwn(id, caller(student)));

        assertThat(read).hasSize(1);
        assertThat(read.getFirst()).contains("from reservation ", "join seat ", "join room ", "where r1_0.id=? and r1_0.user_id=?");
        assertThat(cancel).hasSize(2);
        assertThat(cancel.get(1)).startsWith("update reservation ").endsWith("where id=? and version=?");
    }

    // ---- Helpers ----

    private void bookThree() {
        api.booked(student, catalog.seat(MAIN, "M1"), ten, noon);
        api.booked(student, catalog.seat(SPARE, "S1"), fixture.at(2, "10:00"), fixture.at(2, "12:00"));
        api.booked(student, catalog.seat(MAIN, "M2"), fixture.at(3, "10:00"), fixture.at(3, "12:00"));
    }

    private OffsetDateTime offset(Instant instant) {
        return instant.atZone(fixture.zone()).toOffsetDateTime();
    }

    private static CurrentUser caller(TestUser user) {
        return new CurrentUser(user.id(), Role.STUDENT);
    }
}

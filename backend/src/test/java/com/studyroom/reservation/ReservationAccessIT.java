package com.studyroom.reservation;

import static com.studyroom.support.BookingApi.ADMIN_RESERVATIONS;
import static com.studyroom.support.BookingApi.MY_RESERVATIONS;
import static com.studyroom.support.BookingApi.RESERVATIONS;
import static com.studyroom.support.BookingFixture.MAIN;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.studyroom.security.CurrentUser;
import com.studyroom.security.TokenService;
import com.studyroom.support.ApiClient.Reply;
import com.studyroom.support.BookingApi;
import com.studyroom.support.BookingApiTest;
import com.studyroom.support.BookingFixture;
import com.studyroom.support.BookingFixture.Catalog;
import com.studyroom.support.HeldTransaction;
import com.studyroom.support.LockWaits;
import com.studyroom.user.Role;
import com.studyroom.user.TestUsers;
import com.studyroom.user.TestUsers.TestUser;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Who may do what with reservations, over real HTTP, with accounts as stored in PostgreSQL and
 * changed behind their tokens' backs: no token, students, administrators, disabled accounts,
 * demotions and promotions; and an account disabled while its booking is already under way.
 */
@BookingApiTest
@Timeout(60)
class ReservationAccessIT {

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
    private ReservationAdministrationService administration;

    /** Threads of their own for requests that block, never the common pool, whose size depends on the machine. */
    private final ExecutorService background = Executors.newCachedThreadPool();
    private BookingApi api;
    private Catalog catalog;
    private Instant ten;
    private Instant noon;

    @BeforeEach
    void startFromTheCatalog() {
        catalog = fixture.reset();
        api = new BookingApi(port, tokens, fixture);
        ten = fixture.at(1, "10:00");
        noon = fixture.at(1, "12:00");
    }

    @AfterEach
    void cleanUp() {
        SecurityContextHolder.clearContext();
        background.shutdownNow();
    }

    private <T> CompletableFuture<T> inBackground(Supplier<T> task) {
        return CompletableFuture.supplyAsync(task, background);
    }

    @ParameterizedTest(name = "{0} {1}")
    @CsvSource({"POST, /api/v1/reservations", "GET, /api/v1/reservations/my", "GET, /api/v1/reservations/1",
            "DELETE, /api/v1/reservations/1", "GET, /api/v1/rooms/1/availability", "GET, /api/v1/admin/reservations",
            "DELETE, /api/v1/admin/reservations/1"})
    void everyReservationEndpointNeedsAToken(String method, String path) {
        Reply reply = api.client().send(method, path, null, method.equals("POST") ? "{}" : null);

        reply.problem(401, "AUTHENTICATION_REQUIRED");
        assertThat(reply.headers().firstValue("WWW-Authenticate")).hasValue("Bearer");
    }

    @Test
    void studentsAreDeniedTheAdministrationOfReservations() {
        TestUser student = testUsers.student();
        long id = api.booked(testUsers.student(), catalog.seat(MAIN, "M1"), ten, noon);

        api.get(student, ADMIN_RESERVATIONS).problem(403, "ACCESS_DENIED");
        Reply cancel = api.adminCancel(student, id, "mine now");

        cancel.problem(403, "ACCESS_DENIED");
        assertThat(cancel.headers().firstValue("WWW-Authenticate")).hasValue("Bearer error=\"insufficient_scope\"");
        assertThat(fixture.row(id)).containsEntry("status", "CONFIRMED");
    }

    @Test
    void administratorsBookTheirOwnSeatsUnderTheSameRules() {
        TestUser admin = testUsers.admin();

        long id = api.booked(admin, catalog.seat(MAIN, "M1"), ten, noon);

        assertThat(fixture.row(id)).containsEntry("user_id", admin.id());
        api.book(admin, catalog.seat(MAIN, "M2"), fixture.at(1, "11:00"), fixture.at(1, "13:00"))
                .problem(409, "OVERLAPPING_RESERVATION");
        assertThat(api.get(admin, MY_RESERVATIONS).expect(200).read("$.totalElements", Integer.class)).isEqualTo(1);
    }

    @Test
    void aDisabledAccountLosesAccessAtOnceWithTheTokenItAlreadyHolds() {
        TestUser student = testUsers.student();
        long id = api.booked(student, catalog.seat(MAIN, "M1"), ten, noon);
        String token = api.token(student);

        testUsers.disable(student);

        List<Reply> replies = List.of(
                api.client().post(RESERVATIONS, token, "{}"),
                api.client().get(MY_RESERVATIONS, token),
                api.client().get(RESERVATIONS + "/" + id, token),
                api.client().delete(RESERVATIONS + "/" + id, token));
        assertThat(replies).allSatisfy(reply -> {
            reply.problem(401, "INVALID_ACCESS_TOKEN");
            assertThat(reply.headers().firstValue("WWW-Authenticate")).hasValue("Bearer error=\"invalid_token\"");
        });
        assertThat(fixture.row(id)).containsEntry("status", "CONFIRMED");

        testUsers.enable(student);
        api.client().get(RESERVATIONS + "/" + id, token).expect(200);
    }

    @Test
    void aDemotedAdministratorLosesTheAdministrationAtOnceButKeepsTheirOwnReservations() {
        TestUser admin = testUsers.admin();
        long own = api.booked(admin, catalog.seat(MAIN, "M1"), ten, noon);
        long someoneElses = api.booked(testUsers.student(), catalog.seat(MAIN, "M2"), ten, noon);
        String token = api.token(admin);
        api.client().get(ADMIN_RESERVATIONS, token).expect(200);

        testUsers.changeRole(admin, Role.STUDENT);

        api.client().get(ADMIN_RESERVATIONS, token).problem(403, "ACCESS_DENIED");
        api.client().delete(ADMIN_RESERVATIONS + "/" + someoneElses, token).problem(403, "ACCESS_DENIED");
        api.client().get(RESERVATIONS + "/" + own, token).expect(200);
        assertThat(fixture.row(someoneElses)).containsEntry("status", "CONFIRMED");
    }

    @Test
    void aPromotedStudentGetsTheAdministrationAtOnce() {
        TestUser student = testUsers.student();
        String token = api.token(student);
        api.client().get(ADMIN_RESERVATIONS, token).problem(403, "ACCESS_DENIED");

        testUsers.changeRole(student, Role.ADMIN);

        api.client().get(ADMIN_RESERVATIONS, token).expect(200);
    }

    @Test
    void theAdministrationServiceChecksTheRoleItselfNotOnlyTheUrlRules() {
        SecurityContextHolder.getContext().setAuthentication(UsernamePasswordAuthenticationToken.authenticated(
                "student", null, List.of(new SimpleGrantedAuthority("ROLE_STUDENT"))));
        ReservationSearchCriteria everything = ReservationSearchCriteria.of(null, null, null, null, null, null);
        CurrentUser student = new CurrentUser(1, Role.STUDENT);

        assertThatThrownBy(() -> administration.search(everything, 0, 10, ReservationSort.parse(ReservationSort.DEFAULT)))
                .isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(() -> administration.cancel(1, null, student)).isInstanceOf(AccessDeniedException.class);
    }

    /**
     * The per-request lookup read the account as enabled, because the disabling transaction hadn't
     * committed. The booking then waits for that transaction at the account's row lock, reads the
     * account again once it has committed, and is refused: the booking never relies on the earlier read.
     */
    @Test
    void anAccountDisabledWhileItsBookingWaitsForTheAccountLockIsRefused() throws Exception {
        TestUser student = testUsers.student();
        try (HeldTransaction disabling = HeldTransaction.begin(postgres)) {
            disabling.execute("UPDATE app_user SET enabled = FALSE WHERE id = ?", student.id());
            CompletableFuture<Reply> booking = inBackground(
                    () -> api.book(student, catalog.seat(MAIN, "M1"), ten, noon));

            LockWaits.awaitBlocked(jdbc, 1, "SELECT id, role, enabled FROM app_user");
            assertThat(booking).isNotDone();
            disabling.commit();

            Reply reply = booking.get(30, TimeUnit.SECONDS);
            reply.problem(401, "INVALID_ACCESS_TOKEN");
            assertThat(reply.headers().firstValue("WWW-Authenticate")).hasValue("Bearer error=\"invalid_token\"");
        }
        assertThat(fixture.reservationCount()).isZero();
        testUsers.enable(student);
    }

    /** The other order: the booking holds the account's lock, so the disabling waits, and the booking stands. */
    @Test
    void aDisableThatArrivesWhileTheBookingHoldsTheAccountLockWaitsForIt() throws Exception {
        TestUser student = testUsers.student();
        long seatId = catalog.seat(MAIN, "M1");
        CompletableFuture<Reply> booking;
        try (HeldTransaction seatHolder = HeldTransaction.begin(postgres)) {
            // Holding the seat makes the booking stop after it has locked the account and the room.
            seatHolder.execute("SELECT id FROM seat WHERE id = ? FOR NO KEY UPDATE", seatId);
            booking = inBackground(() -> api.book(student, seatId, ten, noon));
            LockWaits.awaitBlocked(jdbc, 1, "SELECT * FROM seat");

            CompletableFuture<Integer> disabling = inBackground(
                    () -> jdbc.update("UPDATE app_user SET enabled = FALSE WHERE id = ?", student.id()));
            LockWaits.awaitBlocked(jdbc, 1, "UPDATE app_user");
            seatHolder.rollback();

            booking.get(30, TimeUnit.SECONDS).expect(201);
            assertThat(disabling.get(30, TimeUnit.SECONDS)).isEqualTo(1);
        }
        // Booked before the account was disabled; from now on, the account gets nothing.
        assertThat(fixture.reservationCount()).isEqualTo(1);
        api.get(student, MY_RESERVATIONS).problem(401, "INVALID_ACCESS_TOKEN");
        testUsers.enable(student);
    }
}

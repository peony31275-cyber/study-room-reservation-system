package com.studyroom.reservation;

import static com.studyroom.support.BookingFixture.MAIN;
import static org.assertj.core.api.Assertions.assertThat;

import com.jayway.jsonpath.DocumentContext;
import com.studyroom.security.TokenService;
import com.studyroom.support.ApiClient.Reply;
import com.studyroom.support.BookingApi;
import com.studyroom.support.BookingApiTest;
import com.studyroom.support.BookingFixture;
import com.studyroom.support.BookingFixture.Catalog;
import com.studyroom.user.Role;
import com.studyroom.user.TestUsers;
import com.studyroom.user.TestUsers.TestUser;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;

/**
 * Cancellation over real HTTP, by the owner and by administrators: what's recorded, what's kept,
 * that the time is free again at once, the owner's cutoff on both sides of its boundary, the
 * statuses that can't be cancelled, and other students' reservations, which look absent.
 */
@BookingApiTest
class CancellationIT {

    @LocalServerPort
    private int port;

    @Autowired
    private BookingFixture fixture;

    @Autowired
    private TestUsers testUsers;

    @Autowired
    private TokenService tokens;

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

    // ---- The owner ----

    @Test
    void theOwnerCancelsAConfirmedReservationAndItStaysAsHistory() {
        long id = api.booked(student, seat("M1"), ten, noon);
        fixture.clock().advanceBy(Duration.ofMinutes(5));
        Instant now = fixture.clock().instant().truncatedTo(ChronoUnit.MICROS);

        DocumentContext cancelled = api.cancel(student, id).expect(200);

        assertThat(cancelled.read("$.id", Long.class)).isEqualTo(id);
        assertThat(cancelled.read("$.status", String.class)).isEqualTo("CANCELLED");
        assertThat(cancelled.read("$.cancelledAt", String.class)).isEqualTo(now.toString());
        assertThat(cancelled.read("$.cancelledBy", String.class)).isEqualTo("OWNER");
        assertThat(cancelled.read("$.cancellationReason", String.class)).isNull();
        assertThat(cancelled.read("$.seat.label", String.class)).isEqualTo("M1");
        Map<String, Object> row = fixture.row(id);
        assertThat(row).containsEntry("status", "CANCELLED").containsEntry("cancelled_by", student.id())
                .containsEntry("version", 1L).containsEntry("cancellation_reason", null);
        assertThat(((Timestamp) row.get("cancelled_at")).toInstant()).isEqualTo(now);
        // Kept: the owner still finds it, by id and in their list.
        assertThat(api.get(student, BookingApi.RESERVATIONS + "/" + id).expect(200).read("$.status", String.class))
                .isEqualTo("CANCELLED");
        assertThat(api.get(student, BookingApi.MY_RESERVATIONS).expect(200).read("$.totalElements", Integer.class)).isEqualTo(1);
    }

    @Test
    void theCancelledTimeIsFreeAgainAtOnceForAnyoneTheFormerOwnerIncluded() {
        TestUser other = testUsers.student();
        long id = api.booked(student, seat("M1"), ten, noon);
        api.book(other, seat("M1"), ten, noon).problem(409, "SEAT_ALREADY_RESERVED");

        api.cancel(student, id).expect(200);

        api.book(other, seat("M1"), ten, noon).expect(201);
        api.book(student, seat("M2"), ten, noon).expect(201);
        assertThat(fixture.reservationCount()).isEqualTo(3);
    }

    @Test
    void aCancelledReservationCannotBeCancelledAgain() {
        long id = api.booked(student, seat("M1"), ten, noon);
        api.cancel(student, id).expect(200);

        Reply again = api.cancel(student, id);

        assertThat(again.problem(409, "RESERVATION_NOT_CANCELLABLE").read("$.detail", String.class))
                .isEqualTo("Reservation " + id + " is CANCELLED: only a confirmed reservation can be cancelled.");
        assertThat(fixture.row(id)).containsEntry("version", 1L);
    }

    @ParameterizedTest
    @ValueSource(strings = {"CHECKED_IN", "COMPLETED", "NO_SHOW"})
    void onlyAConfirmedReservationCanBeCancelled(String status) {
        // Under way since 07:00 (the clock reads 07:30), or over: statuses only the lifecycle produces.
        long id = fixture.insertReservation(student.id(), catalog.seat(BookingFixture.NIGHT, "N1"), fixture.at(0, "07:00"),
                fixture.at(0, "09:00"), status);
        Map<String, Object> before = fixture.row(id);

        api.cancel(student, id).problem(409, "RESERVATION_NOT_CANCELLABLE");

        assertThat(fixture.row(id)).isEqualTo(before);
    }

    @Test
    void theOwnersCutoffIsFifteenMinutesBeforeTheStartExclusive() {
        long early = api.booked(student, seat("M1"), ten, noon);
        long late = api.booked(testUsers.student(), seat("M2"), ten, noon);
        TestUser lateOwner = ownerOf(late);

        fixture.clock().setInstant(ten.minus(Duration.ofMinutes(15)).minus(Duration.ofNanos(1_000)));
        api.cancel(student, early).expect(200);

        fixture.clock().setInstant(ten.minus(Duration.ofMinutes(15)));
        Reply atTheCutoff = api.cancel(lateOwner, late);
        assertThat(atTheCutoff.problem(409, "CANCELLATION_DEADLINE_PASSED").read("$.detail", String.class))
                .isEqualTo("Reservation " + late + " can no longer be cancelled: cancellations close 15 minutes before the start.");

        fixture.clock().setInstant(ten.plus(Duration.ofMinutes(10)));
        api.cancel(lateOwner, late).problem(409, "CANCELLATION_DEADLINE_PASSED");
        assertThat(fixture.row(late)).containsEntry("status", "CONFIRMED").containsEntry("version", 0L);
    }

    @Test
    void anotherStudentsReservationLooksExactlyLikeOneThatDoesNotExist() {
        long id = api.booked(student, seat("M1"), ten, noon);
        TestUser other = testUsers.student();

        Reply theirs = api.cancel(other, id);
        Reply unknown = api.cancel(other, 999_999);

        assertThat(theirs.problem(404, "RESOURCE_NOT_FOUND").read("$.detail", String.class))
                .isEqualTo("Reservation " + id + " was not found.");
        assertThat(unknown.problem(404, "RESOURCE_NOT_FOUND").read("$.detail", String.class))
                .isEqualTo("Reservation 999999 was not found.");
        assertThat(fixture.row(id)).containsEntry("status", "CONFIRMED").containsEntry("version", 0L);
    }

    @Test
    void anAdministratorCannotUseTheOwnersEndpointForSomeoneElsesReservation() {
        long id = api.booked(student, seat("M1"), ten, noon);

        api.cancel(testUsers.admin(), id).problem(404, "RESOURCE_NOT_FOUND");

        assertThat(fixture.row(id)).containsEntry("status", "CONFIRMED");
    }

    // ---- Administrators ----

    @Test
    void anAdministratorCancelsAnyonesReservationWithAReasonTheOwnerSees() {
        long id = api.booked(student, seat("M1"), ten, noon);
        TestUser admin = testUsers.admin();

        DocumentContext cancelled = api.adminCancel(admin, id, "  Room closed for maintenance  ").expect(200);

        assertThat(cancelled.read("$.status", String.class)).isEqualTo("CANCELLED");
        assertThat(cancelled.read("$.cancelledByUserId", Long.class)).isEqualTo(admin.id());
        assertThat(cancelled.read("$.cancellationReason", String.class)).isEqualTo("Room closed for maintenance");
        assertThat(cancelled.read("$.owner.id", Long.class)).isEqualTo(student.id());
        assertThat(cancelled.read("$.owner.email", String.class)).isEqualTo(student.email());
        Map<String, Object> owner = cancelled.read("$.owner");
        assertThat(owner).containsOnlyKeys("id", "fullName", "email");
        assertThat(fixture.row(id)).containsEntry("cancelled_by", admin.id())
                .containsEntry("cancellation_reason", "Room closed for maintenance");
        // What the owner sees: an administrator cancelled it, and why; not who.
        DocumentContext seen = api.get(student, BookingApi.RESERVATIONS + "/" + id).expect(200);
        assertThat(seen.read("$.cancelledBy", String.class)).isEqualTo("ADMINISTRATOR");
        assertThat(seen.read("$.cancellationReason", String.class)).isEqualTo("Room closed for maintenance");
        assertThat(api.get(student, BookingApi.RESERVATIONS + "/" + id).body()).doesNotContain(String.valueOf(admin.email()));
    }

    @Test
    void anAdministratorMayCancelAfterTheOwnersCutoffAndOnceItHasStartedButNotOnceItHasEnded() {
        TestUser admin = testUsers.admin();
        long started = api.booked(student, seat("M1"), ten, noon);
        long ended = api.booked(testUsers.student(), seat("M2"), fixture.at(1, "08:00"), fixture.at(1, "10:00"));

        fixture.clock().setInstant(ten.plus(Duration.ofMinutes(10)));
        api.adminCancel(admin, started, null).expect(200);

        Reply tooLate = api.adminCancel(admin, ended, null);
        assertThat(tooLate.problem(409, "RESERVATION_NOT_CANCELLABLE").read("$.detail", String.class))
                .isEqualTo("Reservation " + ended + " has already ended, so it's history and can't be cancelled.");
        assertThat(fixture.row(ended)).containsEntry("status", "CONFIRMED");
    }

    @Test
    void anAdministratorCannotCancelACheckedInReservation() {
        long id = fixture.insertReservation(student.id(), catalog.seat(BookingFixture.NIGHT, "N1"), fixture.at(0, "07:00"),
                fixture.at(0, "09:00"), "CHECKED_IN");

        api.adminCancel(testUsers.admin(), id, null).problem(409, "RESERVATION_NOT_CANCELLABLE");
    }

    @Test
    void aBlankReasonCountsAsNone() {
        long id = api.booked(student, seat("M1"), ten, noon);

        DocumentContext cancelled = api.adminCancel(testUsers.admin(), id, "   ").expect(200);

        assertThat(cancelled.read("$.cancellationReason", String.class)).isNull();
        assertThat(fixture.row(id)).containsEntry("cancellation_reason", null);
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"line\nbreak", "tab\there"})
    void aReasonWithControlCharactersIsRefused(String reason) {
        long id = api.booked(student, seat("M1"), ten, noon);

        Reply reply = api.adminCancel(testUsers.admin(), id, reason);

        assertThat(reply.problem(400, "VALIDATION_FAILED").read("$.fieldErrors[0].field", String.class)).isEqualTo("reason");
        assertThat(fixture.row(id)).containsEntry("status", "CONFIRMED");
    }

    @Test
    void aReasonLongerThanTheColumnIsRefused() {
        long id = api.booked(student, seat("M1"), ten, noon);

        api.adminCancel(testUsers.admin(), id, "x".repeat(256)).problem(400, "VALIDATION_FAILED");
        api.adminCancel(testUsers.admin(), id, "x".repeat(255)).expect(200);
    }

    @Test
    void anUnknownReservationIsNotFoundForAdministratorsToo() {
        api.adminCancel(testUsers.admin(), 999_999, null).problem(404, "RESOURCE_NOT_FOUND");
    }

    // ---- Helpers ----

    private long seat(String label) {
        return catalog.seat(MAIN, label);
    }

    /** The fixture account that owns the reservation, rebuilt from its id. */
    private TestUser ownerOf(long reservationId) {
        long userId = (Long) fixture.row(reservationId).get("user_id");
        return new TestUser(userId, null, TestUsers.PASSWORD, Role.STUDENT);
    }
}

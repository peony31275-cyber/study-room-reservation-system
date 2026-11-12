package com.studyroom.room;

import static com.studyroom.support.BookingFixture.MAIN;
import static com.studyroom.support.BookingFixture.SPARE;
import static org.assertj.core.api.Assertions.assertThat;

import com.studyroom.security.TokenService;
import com.studyroom.support.ApiClient.Reply;
import com.studyroom.support.BookingApi;
import com.studyroom.support.BookingApiTest;
import com.studyroom.support.BookingFixture;
import com.studyroom.support.BookingFixture.Catalog;
import com.studyroom.user.TestUsers;
import com.studyroom.user.TestUsers.TestUser;
import java.time.Instant;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Deactivating a room, or retiring a seat, while reservations exist, over real HTTP: refused with
 * 409 while a confirmed or checked-in reservation hasn't ended, never cancelling it, and allowed once
 * only history is left. The races between a booking and a deactivation are in
 * {@code BookingConcurrencyIT}.
 */
@BookingApiTest
class ReservationAwareDeactivationIT {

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

    private BookingApi api;
    private Catalog catalog;
    private TestUser admin;
    private TestUser student;
    private Instant ten;
    private Instant noon;

    @BeforeEach
    void startFromTheCatalog() {
        catalog = fixture.reset();
        api = new BookingApi(port, tokens, fixture);
        admin = testUsers.admin();
        student = testUsers.student();
        ten = fixture.at(1, "10:00");
        noon = fixture.at(1, "12:00");
    }

    // ---- Rooms ----

    @Test
    void aRoomWithAnUpcomingReservationCannotBeDeactivatedAndNothingChanges() {
        long id = api.booked(student, seat("M3"), ten, noon);
        long room = catalog.room(MAIN);

        Reply reply = api.deactivateRoom(admin, room, 0);

        assertThat(reply.problem(409, "ROOM_HAS_ACTIVE_RESERVATIONS").read("$.detail", String.class)).isEqualTo("Room " + room
                + " has confirmed or checked-in reservations that haven't ended, so it can't be deactivated. Nothing was "
                + "changed. Reservations are never cancelled automatically: cancel them first, or deactivate the room once "
                + "they have ended.");
        assertThat(roomState(room)).isEqualTo(Map.of("active", true, "version", 0L));
        assertThat(fixture.row(id)).containsEntry("status", "CONFIRMED").containsEntry("version", 0L);
    }

    @Test
    void aCheckedInReservationUnderWayBlocksTheRoomToo() {
        // Checked in from 07:00 to 09:00 today; the clock reads 07:30.
        fixture.insertReservation(student.id(), seat("M1"), fixture.at(0, "07:00"), fixture.at(0, "09:00"), "CHECKED_IN");

        api.deactivateRoom(admin, catalog.room(MAIN), 0).problem(409, "ROOM_HAS_ACTIVE_RESERVATIONS");
    }

    @Test
    void historyAndReservationsThatHaveEndedDoNotBlock() {
        long room = catalog.room(MAIN);
        fixture.insertReservation(student.id(), seat("M1"), fixture.at(1, "10:00"), fixture.at(1, "11:00"), "CANCELLED");
        fixture.insertReservation(student.id(), seat("M2"), fixture.at(-1, "10:00"), fixture.at(-1, "11:00"), "COMPLETED");
        fixture.insertReservation(student.id(), seat("M3"), fixture.at(-2, "10:00"), fixture.at(-2, "11:00"), "NO_SHOW");
        // Still CONFIRMED but over: the lifecycle job will settle it; it blocks nothing.
        fixture.insertReservation(student.id(), seat("M4"), fixture.at(-1, "14:00"), fixture.at(-1, "15:00"), "CONFIRMED");

        api.deactivateRoom(admin, room, 0).expect(200);

        assertThat(roomState(room)).isEqualTo(Map.of("active", false, "version", 1L));
        assertThat(fixture.reservationCount()).isEqualTo(4);
    }

    @Test
    void aReservationStopsBlockingTheInstantItEnds() {
        api.booked(student, seat("M1"), ten, noon);
        fixture.clock().setInstant(noon.minusNanos(1_000));
        api.deactivateRoom(admin, catalog.room(MAIN), 0).problem(409, "ROOM_HAS_ACTIVE_RESERVATIONS");

        fixture.clock().setInstant(noon);

        api.deactivateRoom(admin, catalog.room(MAIN), 0).expect(200);
    }

    @Test
    void reservationsInOtherRoomsDoNotBlock() {
        api.booked(student, catalog.seat(SPARE, "S1"), ten, noon);

        api.deactivateRoom(admin, catalog.room(MAIN), 0).expect(200);
    }

    @Test
    void aReservationOnARetiredSeatStillBlocksItsRoom() {
        // Only possible for data written around the API: a retired seat can't have one otherwise.
        fixture.insertReservation(student.id(), seat("M9"), ten, noon, "CONFIRMED");

        api.deactivateRoom(admin, catalog.room(MAIN), 0).problem(409, "ROOM_HAS_ACTIVE_RESERVATIONS");
    }

    @Test
    void onceTheReservationIsCancelledTheRoomCanBeDeactivatedAndReactivated() {
        long id = api.booked(student, seat("M1"), ten, noon);
        long room = catalog.room(MAIN);
        api.deactivateRoom(admin, room, 0).problem(409, "ROOM_HAS_ACTIVE_RESERVATIONS");

        api.cancel(student, id).expect(200);

        api.deactivateRoom(admin, room, 0).expect(200);
        api.client().patch("/api/v1/admin/rooms/" + room + "/status", api.token(admin), Map.of("active", true, "version", 1))
                .expect(200);
        assertThat(roomState(room)).isEqualTo(Map.of("active", true, "version", 2L));
    }

    @Test
    void aStaleVersionIsReportedBeforeAnyReservation() {
        long room = catalog.room(MAIN);
        api.booked(student, seat("M1"), ten, noon);

        api.deactivateRoom(admin, room, 7).problem(409, "OPTIMISTIC_LOCK_CONFLICT");
    }

    @Test
    void deactivatingARoomThatIsAlreadyInactiveChangesNothingAndLooksAtNothing() {
        long room = catalog.room(BookingFixture.CLOSED);
        // Only possible for data written around the API, as the room is closed.
        fixture.insertReservation(student.id(), catalog.seat(BookingFixture.CLOSED, "C1"), ten, noon, "CONFIRMED");

        api.deactivateRoom(admin, room, 0).expect(200);

        assertThat(roomState(room)).isEqualTo(Map.of("active", false, "version", 0L));
    }

    // ---- Seats ----

    @Test
    void aSeatWithAnUpcomingReservationCannotBeRetiredButItsNeighboursCan() {
        long id = api.booked(student, seat("M1"), ten, noon);

        Reply reply = api.retireSeat(admin, seat("M1"), 0);

        assertThat(reply.problem(409, "SEAT_HAS_ACTIVE_RESERVATIONS").read("$.detail", String.class)).isEqualTo("Seat "
                + seat("M1") + " has confirmed or checked-in reservations that haven't ended, so it can't be retired. Nothing "
                + "was changed. Reservations are never cancelled automatically: cancel them first, or retire the seat once "
                + "they have ended.");
        assertThat(jdbc.queryForMap("SELECT active, version FROM seat WHERE id = ?", seat("M1")))
                .isEqualTo(Map.of("active", true, "version", 0L));
        assertThat(fixture.row(id)).containsEntry("status", "CONFIRMED");
        api.retireSeat(admin, seat("M2"), 0).expect(200);
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"CANCELLED", "COMPLETED", "NO_SHOW"})
    void aSeatWhoseReservationsAreHistoryCanBeRetired(String status) {
        fixture.insertReservation(student.id(), seat("M1"), fixture.at(-1, "10:00"), fixture.at(-1, "11:00"), status);

        api.retireSeat(admin, seat("M1"), 0).expect(200);
    }

    @Test
    void otherChangesToASeatWithReservationsAreAllowed() {
        api.booked(student, seat("M1"), ten, noon);

        api.client().patch("/api/v1/admin/seats/" + seat("M1"), api.token(admin),
                Map.of("label", "M1A", "hasPowerOutlet", false, "version", 0)).expect(200);
        api.client().patch("/api/v1/admin/seats/" + seat("M1"), api.token(admin), Map.of("active", true, "version", 1))
                .expect(200);
    }

    @Test
    void aRetirementInTheSameRequestAsARelabelIsRefusedWhole() {
        api.booked(student, seat("M1"), ten, noon);

        api.client().patch("/api/v1/admin/seats/" + seat("M1"), api.token(admin),
                Map.of("label", "M1A", "active", false, "version", 0)).problem(409, "SEAT_HAS_ACTIVE_RESERVATIONS");

        assertThat(jdbc.queryForObject("SELECT label FROM seat WHERE id = ?", String.class, seat("M1"))).isEqualTo("M1");
    }

    // ---- Helpers ----

    private long seat(String label) {
        return catalog.seat(MAIN, label);
    }

    private Map<String, Object> roomState(long roomId) {
        return jdbc.queryForMap("SELECT active, version FROM room WHERE id = ?", roomId);
    }
}

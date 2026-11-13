package com.studyroom.room;

import static com.studyroom.support.BookingFixture.MAIN;
import static com.studyroom.support.BookingFixture.NIGHT;
import static com.studyroom.support.BookingFixture.SPARE;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.studyroom.reservation.BookingPolicy;
import com.studyroom.security.TokenService;
import com.studyroom.support.ApiClient.Reply;
import com.studyroom.support.BookingApi;
import com.studyroom.support.BookingApiTest;
import com.studyroom.support.BookingFixture;
import com.studyroom.support.BookingFixture.Catalog;
import com.studyroom.support.BookingFixture.ExtraRoom;
import com.studyroom.support.HeldTransaction;
import com.studyroom.support.LockWaits;
import com.studyroom.support.Race;
import com.studyroom.support.ReservationInvariants;
import com.studyroom.user.TestUsers;
import com.studyroom.user.TestUsers.TestUser;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZonedDateTime;
import java.time.zone.ZoneOffsetTransition;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Predicate;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Changing a room's opening hours while reservations exist, over real HTTP: hours that still hold
 * every confirmed or checked-in reservation that hasn't ended are applied; hours that would leave one
 * out are refused with 409 {@code OPENING_HOURS_CONFLICT}, and nothing changes, neither the room, nor
 * the other fields sent along, nor the reservations. The rule is the booking's, in the library's local
 * time: start and end on one date, within the hours, both ends inclusive, across daylight-saving
 * changes. Bookings and changes race safely, in both orders.
 */
@BookingApiTest
class OpeningHoursChangeIT {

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
    private BookingPolicy policy;

    private BookingApi api;
    private Catalog catalog;
    private TestUser admin;
    private TestUser student;
    private Instant ten;
    private Instant noon;
    private final ExecutorService background = Executors.newCachedThreadPool();

    @BeforeEach
    void startFromTheCatalog() {
        catalog = fixture.reset();
        api = new BookingApi(port, tokens, fixture);
        admin = testUsers.admin();
        student = testUsers.student();
        ten = fixture.at(1, "10:00");
        noon = fixture.at(1, "12:00");
    }

    @AfterEach
    void stopBackgroundThreads() {
        background.shutdownNow();
    }

    // ---- Hours that keep every reservation ----

    @Test
    void longerHoursKeepEveryReservationAsItWas() {
        long id = api.booked(student, seat(MAIN, "M1"), ten, noon);
        Map<String, Object> before = fixture.row(id);

        Reply changed = changeHours(room(MAIN), "07:00", "23:00", 0);

        assertThat(changed.expect(200).<Map<String, Object>>read("$.openingHours"))
                .isEqualTo(Map.of("opensAt", "07:00:00", "closesAt", "23:00:00"));
        assertThat(hours(room(MAIN))).isEqualTo(Map.of("opens_at", "07:00:00", "closes_at", "23:00:00", "version", 1L));
        assertThat(fixture.row(id)).isEqualTo(before);
    }

    @Test
    void shorterHoursForARoomWithoutReservationsAreApplied() {
        changeHours(room(MAIN), "09:00", "18:00", 0).expect(200);

        assertThat(hours(room(MAIN))).isEqualTo(Map.of("opens_at", "09:00:00", "closes_at", "18:00:00", "version", 1L));
    }

    @Test
    void hoursMayShrinkRightUpToTheReservationsTheyHold() {
        api.booked(student, seat(MAIN, "M1"), ten, noon);

        // Inclusive at both ends, as for bookings: 10:00 to 12:00 fits 10:00 to 12:00.
        changeHours(room(MAIN), "10:00", "12:00", 0).expect(200);
    }

    // ---- Hours that would leave a reservation out ----

    @ParameterizedTest(name = "{0} to {1}")
    @CsvSource({"10:30, 22:00", "08:00, 11:30", "12:00, 22:00", "08:00, 10:00"})
    void hoursThatWouldLeaveOutAnUpcomingReservationAreRefusedAndNothingChanges(String opensAt, String closesAt) {
        long id = api.booked(student, seat(MAIN, "M1"), ten, noon);
        long room = room(MAIN);
        Map<String, Object> roomBefore = roomRow(room);
        Map<String, Object> reservationBefore = fixture.row(id);

        // A new name comes along: the whole request is refused, the name with it.
        Reply refused = api.client().patch("/api/v1/admin/rooms/" + room, api.token(admin), Map.of("name", "Renamed",
                "openingHours", Map.of("opensAt", opensAt, "closesAt", closesAt), "version", 0));

        assertThat(refused.problem(409, "OPENING_HOURS_CONFLICT").read("$.detail", String.class)).isEqualTo(
                "The new opening hours of room " + room + ", " + opensAt + " to " + closesAt + ", would leave out 1 "
                        + "confirmed or checked-in reservation that hasn't ended. Nothing was changed. Reservations are "
                        + "never cancelled or moved automatically: cancel them first, or change the hours once they "
                        + "have ended.");
        assertThat(roomRow(room)).as("name, hours, version and update time").isEqualTo(roomBefore);
        assertThat(fixture.row(id)).isEqualTo(reservationBefore);
    }

    @Test
    void theRefusalCountsTheReservationsItWouldLeaveOut() {
        api.booked(student, seat(MAIN, "M1"), fixture.at(1, "08:00"), fixture.at(1, "09:00"));
        api.booked(testUsers.student(), seat(MAIN, "M2"), fixture.at(2, "08:30"), fixture.at(2, "10:00"));
        api.booked(testUsers.student(), seat(MAIN, "M3"), fixture.at(1, "13:00"), fixture.at(1, "15:00"));

        Reply refused = changeHours(room(MAIN), "09:00", "22:00", 0);

        assertThat(refused.problem(409, "OPENING_HOURS_CONFLICT").read("$.detail", String.class))
                .contains("would leave out 2 confirmed or checked-in reservations that haven't ended.");
    }

    /**
     * A checked-in reservation under way, 07:00 to 09:00 today, with the clock at 07:30, in the room
     * open through the night. Closing at 08:30 would end the day before it does; opening at 07:30 would
     * start the day after it began. A reservation under way counts whole, its past part included.
     */
    @Test
    void aCheckedInReservationUnderWayBlocksHoursThatWouldCutIntoIt() {
        long room = room(NIGHT);
        fixture.insertReservation(student.id(), seat(NIGHT, "N1"), fixture.at(0, "07:00"), fixture.at(0, "09:00"), "CHECKED_IN");

        changeHours(room, "00:00", "08:30", 0).problem(409, "OPENING_HOURS_CONFLICT");
        changeHours(room, "07:30", "23:30", 0).problem(409, "OPENING_HOURS_CONFLICT");

        changeHours(room, "07:00", "23:30", 0).expect(200);
    }

    @Test
    void aReservationStopsBlockingTheInstantItEnds() {
        long room = room(NIGHT);
        fixture.insertReservation(student.id(), seat(NIGHT, "N1"), fixture.at(0, "07:00"), fixture.at(0, "09:00"), "CHECKED_IN");
        fixture.clock().setInstant(fixture.at(0, "09:00").minusNanos(1_000));
        changeHours(room, "08:00", "23:30", 0).problem(409, "OPENING_HOURS_CONFLICT");

        fixture.clock().setInstant(fixture.at(0, "09:00"));

        changeHours(room, "08:00", "23:30", 0).expect(200);
    }

    @Test
    void historyAndReservationsOfOtherRoomsDoNotBlock() {
        fixture.insertReservation(student.id(), seat(MAIN, "M1"), fixture.at(1, "08:00"), fixture.at(1, "09:00"), "CANCELLED");
        fixture.insertReservation(student.id(), seat(MAIN, "M2"), fixture.at(-1, "08:00"), fixture.at(-1, "09:00"), "COMPLETED");
        fixture.insertReservation(student.id(), seat(MAIN, "M3"), fixture.at(-2, "08:00"), fixture.at(-2, "09:00"), "NO_SHOW");
        // Still CONFIRMED but over: the lifecycle job will settle it; it blocks nothing.
        fixture.insertReservation(student.id(), seat(MAIN, "M4"), fixture.at(-1, "20:00"), fixture.at(-1, "21:00"), "CONFIRMED");
        api.booked(testUsers.student(), seat(SPARE, "S1"), fixture.at(1, "08:00"), fixture.at(1, "09:00"));

        changeHours(room(MAIN), "10:00", "18:00", 0).expect(200);
    }

    @Test
    void aStaleVersionIsRefusedAsBeforeAndUnchangedHoursAreNoChange() {
        api.booked(student, seat(MAIN, "M1"), ten, noon);

        changeHours(room(MAIN), "12:00", "22:00", 3).problem(409, "OPTIMISTIC_LOCK_CONFLICT");
        // The current hours, sent again: nothing to change, nothing to check, the version stays.
        changeHours(room(MAIN), "08:00", "22:00", 0).expect(200);
        assertThat(hours(room(MAIN))).containsEntry("version", 0L);
    }

    // ---- Daylight-saving changes ----

    /**
     * On the night the clocks go forward, from 01:00 to 03:00 local is one hour: 02:00 to 03:00
     * doesn't exist. A reservation over exactly that hour, in the room open through the night, is read
     * in local time: it starts at 01:00 and ends at 03:00, so 01:00 and 03:00 are the tightest hours
     * that hold it. With a fixed offset, the standard one (-08:00) would read its end as 02:00, and the
     * daylight one (-07:00) its start as 02:00: both would let a change through that cuts into it.
     */
    @Test
    void onTheNightTheClocksGoForwardTheHoursAreReadInLocalTime() {
        LocalDate night = nextTransition(ZoneOffsetTransition::isGap).getDateTimeBefore().toLocalDate();
        fixture.clock().setInstant(local(night.minusDays(3), "07:30"));
        long room = room(NIGHT);
        Instant start = local(night, "01:00");
        Instant end = local(night, "03:00");
        assertThat(Duration.between(start, end)).as("an hour of elapsed time").isEqualTo(Duration.ofHours(1));
        api.booked(student, seat(NIGHT, "N1"), start, end);

        changeHours(room, "01:30", "23:30", 0).problem(409, "OPENING_HOURS_CONFLICT");
        changeHours(room, "00:00", "02:30", 0).problem(409, "OPENING_HOURS_CONFLICT");
        changeHours(room, "01:00", "03:00", 0).expect(200);
    }

    /**
     * On the night the clocks go back, local 01:00 to 02:00 happens twice. A reservation from the
     * second 01:00 (PST, -08:00) to 02:30 starts at 01:00 local time, so an opening time of 01:30 would
     * leave it out. A check that compared instants, opening hours placed at the first 01:30 (PDT,
     * -07:00), would wrongly let that through: the reservation starts half an hour after that instant.
     */
    @Test
    void onTheNightTheClocksGoBackTheHoursAreReadInLocalTime() {
        LocalDate night = nextTransition(ZoneOffsetTransition::isOverlap).getDateTimeBefore().toLocalDate();
        fixture.clock().setInstant(local(night.minusDays(3), "07:30"));
        long room = room(NIGHT);
        Instant secondOne = ZonedDateTime.of(night, LocalTime.of(1, 0), fixture.zone()).withLaterOffsetAtOverlap().toInstant();
        Instant end = local(night, "02:30");
        assertThat(Duration.between(secondOne, end)).isEqualTo(Duration.ofMinutes(90));
        api.booked(student, seat(NIGHT, "N1"), secondOne, end);

        changeHours(room, "01:30", "23:30", 0).problem(409, "OPENING_HOURS_CONFLICT");
        changeHours(room, "00:00", "02:00", 0).problem(409, "OPENING_HOURS_CONFLICT");
        changeHours(room, "01:00", "02:30", 0).expect(200);
    }

    // ---- Races with bookings ----

    @Test
    void aBookingHoldingTheRoomMakesAnHoursChangeWaitThenCountItsReservation() throws Exception {
        long room = room(MAIN);
        try (HeldTransaction gate = lockReservationTable()) {
            CompletableFuture<Reply> booking = inBackground(() -> api.book(student, seat(MAIN, "M1"), ten, noon));
            // It holds the student, the room (shared) and the seat, and waits at its quota count.
            LockWaits.awaitBlocked(jdbc, 1, "SELECT count(*) FROM reservation");
            CompletableFuture<Reply> change = inBackground(() -> changeHours(room, "12:00", "22:00", 0));
            LockWaits.awaitBlocked(jdbc, 1, "SELECT * FROM room WHERE id");
            gate.rollback();

            booking.get(30, SECONDS).expect(201);
            change.get(30, SECONDS).problem(409, "OPENING_HOURS_CONFLICT");
        }
        assertThat(hours(room)).isEqualTo(Map.of("opens_at", "08:00:00", "closes_at", "22:00:00", "version", 0L));
    }

    @Test
    void anHoursChangeHoldingTheRoomMakesTheBookingWaitThenMeetTheNewHours() throws Exception {
        long room = room(MAIN);
        try (HeldTransaction gate = lockReservationTable()) {
            CompletableFuture<Reply> change = inBackground(() -> changeHours(room, "12:00", "22:00", 0));
            // It holds the room, and waits at its count of the reservations the new hours would leave out.
            LockWaits.awaitBlocked(jdbc, 1, "SELECT count(*) FROM reservation");
            CompletableFuture<Reply> booking = inBackground(() -> api.book(student, seat(MAIN, "M1"), ten, noon));
            LockWaits.awaitBlocked(jdbc, 1, "SELECT * FROM room");
            gate.rollback();

            change.get(30, SECONDS).expect(200);
            booking.get(30, SECONDS).problem(400, "OUTSIDE_OPENING_HOURS");
        }
        assertThat(fixture.reservationCount()).isZero();
    }

    /**
     * Ten rounds, each on a new room of ten seats: a change of its hours to 12:00-22:00 and ten
     * bookings of 10:00-12:00 there, all at once. Either the change takes the room's lock before any
     * booking has committed, applies, and every booking then meets the new hours (400); or a booking
     * commits first, the change finds it and is refused, and every booking succeeds. No reservation is
     * ever left outside its room's hours.
     */
    @Test
    void anHoursChangeRacingTenBookingsNeverLeavesAReservationOutsideTheHours() throws Exception {
        int appliedFirst = 0;
        for (int round = 1; round <= 10; round++) {
            ExtraRoom room = fixture.addRoom("BK-HOURS-" + round, "08:00", "22:00", 10);
            List<Supplier<Reply>> requests = new ArrayList<>();
            requests.add(() -> changeHours(room.id(), "12:00", "22:00", 0));
            for (long seat : room.seats()) {
                TestUser booker = testUsers.student();
                requests.add(() -> api.book(booker, seat, ten, noon));
            }

            Race.Result race = Race.run(requests);

            LoggerFactory.getLogger(OpeningHoursChangeIT.class).info("Round {}: an hours change and 10 bookings: {}",
                    round, race.describe());
            Reply change = race.replies().getFirst();
            List<Reply> bookings = race.replies().subList(1, 11);
            if (change.status() == 200) {
                appliedFirst++;
                assertThat(bookings).allSatisfy(reply -> reply.problem(400, "OUTSIDE_OPENING_HOURS"));
            } else {
                change.problem(409, "OPENING_HOURS_CONFLICT");
                assertThat(bookings).allSatisfy(reply -> reply.expect(201));
            }
        }
        LoggerFactory.getLogger(OpeningHoursChangeIT.class).info(
                "Hours change against 10 bookings, 10 rounds: applied first {} times, refused {} times", appliedFirst,
                10 - appliedFirst);
        new ReservationInvariants(jdbc, policy).assertHold(fixture.clock().instant());
    }

    // ---- Helpers ----

    private Reply changeHours(long roomId, String opensAt, String closesAt, long version) {
        return api.client().patch("/api/v1/admin/rooms/" + roomId, api.token(admin),
                Map.of("openingHours", Map.of("opensAt", opensAt, "closesAt", closesAt), "version", version));
    }

    private Map<String, Object> hours(long roomId) {
        return jdbc.queryForMap("SELECT opens_at::text AS opens_at, closes_at::text AS closes_at, version FROM room WHERE id = ?",
                roomId);
    }

    private Map<String, Object> roomRow(long roomId) {
        return jdbc.queryForMap("""
                SELECT code, name, opens_at::text AS opens_at, closes_at::text AS closes_at, active, version,
                       updated_at::text AS updated_at
                FROM room WHERE id = ?
                """, roomId);
    }

    private long room(String code) {
        return catalog.room(code);
    }

    private long seat(String roomCode, String label) {
        return catalog.seat(roomCode, label);
    }

    private <T> CompletableFuture<T> inBackground(Supplier<T> task) {
        return CompletableFuture.supplyAsync(task, background);
    }

    /**
     * Locks the {@code reservation} table against everyone: a request stops at its first statement
     * that reads reservations, still holding every row lock it took before.
     */
    private HeldTransaction lockReservationTable() {
        HeldTransaction gate = HeldTransaction.begin(postgres);
        gate.execute("LOCK TABLE reservation IN ACCESS EXCLUSIVE MODE");
        return gate;
    }

    private ZoneOffsetTransition nextTransition(Predicate<ZoneOffsetTransition> kind) {
        ZoneOffsetTransition transition = fixture.zone().getRules().nextTransition(fixture.clock().instant());
        while (transition != null && !kind.test(transition)) {
            transition = fixture.zone().getRules().nextTransition(transition.getInstant());
        }
        assumeTrue(transition != null, "the library's time zone has no daylight-saving changes");
        return transition;
    }

    /** A local time in the library's zone; the earlier one in the repeated hour. */
    private Instant local(LocalDate date, String time) {
        return date.atTime(LocalTime.parse(time)).atZone(fixture.zone()).toInstant();
    }
}

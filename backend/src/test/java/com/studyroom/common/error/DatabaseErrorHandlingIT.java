package com.studyroom.common.error;

import static org.assertj.core.api.Assertions.assertThat;

import com.jayway.jsonpath.DocumentContext;
import com.jayway.jsonpath.JsonPath;
import com.studyroom.reservation.Reservation;
import com.studyroom.room.Room;
import com.studyroom.room.RoomType;
import com.studyroom.room.Seat;
import com.studyroom.security.TokenService;
import com.studyroom.support.TestcontainersConfiguration;
import com.studyroom.user.Role;
import com.studyroom.user.TestUsers;
import com.studyroom.user.User;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalTime;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Database errors from a real PostgreSQL 18 container, translated into problem responses over real
 * HTTP.
 *
 * <p>A test-only controller calls a {@code @Repository} probe. The probe writes through JPA and
 * JDBC exactly as production code will, so the exceptions are genuine PostgreSQL errors, wrapped
 * the way Spring and Hibernate wrap them. Both classes are nested here, so no other context
 * contains them. Requests carry the access token of a fixture student, as every API call must.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({TestcontainersConfiguration.class, TestUsers.class, DatabaseErrorHandlingIT.DatabaseProbe.class,
        DatabaseErrorHandlingIT.ProbeController.class})
class DatabaseErrorHandlingIT {

    /** Makes every code, email and label unique, because some probes commit data. */
    private static final AtomicInteger SEQUENCE = new AtomicInteger();

    @LocalServerPort
    private int port;

    @Autowired
    private TokenService tokens;

    @Autowired
    private TestUsers testUsers;

    private final HttpClient http = HttpClient.newHttpClient();

    // ---- Known unique constraints: specific codes ----

    @Test
    void aDuplicateEmailBecomes409DuplicateEmail() throws Exception {
        String email = "duplicate" + SEQUENCE.incrementAndGet() + "@example.com";

        HttpResponse<String> response = post("/test/database/duplicate-email?email=" + email);

        DocumentContext json = assertProblem(response, HttpStatus.CONFLICT, ErrorCode.DUPLICATE_EMAIL,
                "/test/database/duplicate-email");
        assertThat(json.read("$.detail", String.class)).isEqualTo("An account with this email address already exists.");
        assertThat(response.body()).doesNotContain(email, "duplicate key", "app_user_email_unique", "insert", "Key (");
    }

    @Test
    void aDuplicateRoomCodeBecomes409DuplicateRoomCode() throws Exception {
        HttpResponse<String> response = post("/test/database/duplicate-room-code?code=DUP-" + SEQUENCE.incrementAndGet());

        assertProblem(response, HttpStatus.CONFLICT, ErrorCode.DUPLICATE_ROOM_CODE, "/test/database/duplicate-room-code");
        assertThat(response.body()).doesNotContain("room_code_unique");
    }

    @Test
    void aDuplicateSeatLabelBecomes409DuplicateSeatLabel() throws Exception {
        HttpResponse<String> response = post("/test/database/duplicate-seat-label?code=SEATS-" + SEQUENCE.incrementAndGet());

        assertProblem(response, HttpStatus.CONFLICT, ErrorCode.DUPLICATE_SEAT_LABEL, "/test/database/duplicate-seat-label");
        assertThat(response.body()).doesNotContain("seat_room_label_unique");
    }

    // ---- Reservation exclusion constraints: specific codes ----

    @Test
    void anOverlappingReservationOfTheSameSeatBecomes409SeatAlreadyReserved() throws Exception {
        HttpResponse<String> response = post("/test/database/seat-already-reserved?code=RES-" + SEQUENCE.incrementAndGet());

        DocumentContext json = assertProblem(response, HttpStatus.CONFLICT, ErrorCode.SEAT_ALREADY_RESERVED,
                "/test/database/seat-already-reserved");
        assertThat(json.read("$.detail", String.class)).isEqualTo("The seat is already reserved for an overlapping time.");
        assertThat(response.body()).doesNotContain(
                "reservation_seat_no_overlap", "exclusion", "conflicting key", "tstzrange", "Key (", "2026-11-20");
    }

    @Test
    void anOverlappingReservationOfTheSameStudentBecomes409OverlappingReservation() throws Exception {
        HttpResponse<String> response = post("/test/database/overlapping-reservation?code=RES-" + SEQUENCE.incrementAndGet());

        DocumentContext json = assertProblem(response, HttpStatus.CONFLICT, ErrorCode.OVERLAPPING_RESERVATION,
                "/test/database/overlapping-reservation");
        assertThat(json.read("$.detail", String.class)).isEqualTo("You already have a reservation for an overlapping time.");
        assertThat(response.body()).doesNotContain(
                "reservation_user_no_overlap", "exclusion", "conflicting key", "tstzrange", "Key (", "2026-11-20");
    }

    @Test
    void aStatusChangeOutsideTheLifecycleBecomes400DataIntegrityViolation() throws Exception {
        HttpResponse<String> response = post("/test/database/revived-reservation?code=RES-" + SEQUENCE.incrementAndGet());

        DocumentContext json = assertProblem(response, HttpStatus.BAD_REQUEST, ErrorCode.DATA_INTEGRITY_VIOLATION,
                "/test/database/revived-reservation");
        assertThat(json.read("$.detail", String.class)).isEqualTo(DatabaseErrorTranslator.INVALID_DATA_DETAIL);
        assertThat(response.body()).doesNotContain("reservation_status_transition_allowed", "CANCELLED", "cannot change");
    }

    // ---- Optimistic locking ----

    @Test
    void anUpdateFromAStaleCopyBecomes409OptimisticLockConflict() throws Exception {
        HttpResponse<String> response = post("/test/database/stale-room-update?code=STALE-" + SEQUENCE.incrementAndGet());

        assertProblem(response, HttpStatus.CONFLICT, ErrorCode.OPTIMISTIC_LOCK_CONFLICT, "/test/database/stale-room-update");
        assertThat(response.body()).doesNotContain("com.studyroom", "Row was updated or deleted");
    }

    // ---- Unrecognized integrity violations: generic, safe answers ----

    @Test
    void anUnmappedCheckViolationBecomes400DataIntegrityViolation() throws Exception {
        HttpResponse<String> response = post("/test/database/invalid-opening-hours?code=HOURS-" + SEQUENCE.incrementAndGet());

        DocumentContext json = assertProblem(response, HttpStatus.BAD_REQUEST, ErrorCode.DATA_INTEGRITY_VIOLATION,
                "/test/database/invalid-opening-hours");
        assertThat(json.read("$.detail", String.class)).isEqualTo(DatabaseErrorTranslator.INVALID_DATA_DETAIL);
        assertThat(response.body()).doesNotContain("room_hours_valid", "check constraint", "INSERT");
    }

    @Test
    void aValueTooLongForItsColumnBecomes400DataIntegrityViolation() throws Exception {
        HttpResponse<String> response = post("/test/database/overlong-room-code");

        DocumentContext json = assertProblem(response, HttpStatus.BAD_REQUEST, ErrorCode.DATA_INTEGRITY_VIOLATION,
                "/test/database/overlong-room-code");
        assertThat(json.read("$.detail", String.class)).isEqualTo(DatabaseErrorTranslator.INVALID_DATA_DETAIL);
        assertThat(response.body()).doesNotContain("value too long", "character varying", "OVERLONG");
    }

    @Test
    void anUnmappedUniqueViolationBecomes409ResourceConflict() throws Exception {
        HttpResponse<String> response = post("/test/database/duplicate-amenity?code=AMEN-" + SEQUENCE.incrementAndGet());

        DocumentContext json = assertProblem(response, HttpStatus.CONFLICT, ErrorCode.RESOURCE_CONFLICT,
                "/test/database/duplicate-amenity");
        assertThat(json.read("$.detail", String.class)).isEqualTo(DatabaseErrorTranslator.CONFLICT_DETAIL);
        assertThat(response.body()).doesNotContain("room_amenity_pkey");
    }

    @Test
    void aReferenceToAMissingRowBecomes409ResourceConflict() throws Exception {
        HttpResponse<String> response = post("/test/database/seat-without-room");

        assertProblem(response, HttpStatus.CONFLICT, ErrorCode.RESOURCE_CONFLICT, "/test/database/seat-without-room");
        assertThat(response.body()).doesNotContain("seat_room_fk", "foreign key");
    }

    @Test
    void deletingARowThatIsStillReferencedBecomes409ResourceConflict() throws Exception {
        HttpResponse<String> response = post("/test/database/delete-room-with-seats?code=DEL-" + SEQUENCE.incrementAndGet());

        assertProblem(response, HttpStatus.CONFLICT, ErrorCode.RESOURCE_CONFLICT, "/test/database/delete-room-with-seats");
        assertThat(response.body()).doesNotContain("RESTRICT", "seat_room_fk");
    }

    // ---- Other database errors ----

    @Test
    void aDatabaseErrorThatIsNotAnIntegrityViolationBecomes500WithoutSql() throws Exception {
        HttpResponse<String> response = post("/test/database/broken-query");

        DocumentContext json = assertProblem(response, HttpStatus.INTERNAL_SERVER_ERROR, ErrorCode.INTERNAL_SERVER_ERROR,
                "/test/database/broken-query");
        assertThat(json.read("$.detail", String.class)).isEqualTo("An unexpected error occurred.");
        assertThat(response.body())
                .doesNotContain("SELECT", "no_such_table", "secret_column", "bad SQL grammar", "PSQLException");
    }

    // ---- Helpers ----

    private HttpResponse<String> post(String pathAndQuery) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + pathAndQuery))
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + tokens.issue(testUsers.student().id(), Role.STUDENT).value())
                .POST(HttpRequest.BodyPublishers.noBody())
                .build();
        return http.send(request, HttpResponse.BodyHandlers.ofString());
    }

    /** Asserts an RFC 9457 problem with this API's members, and a fresh timestamp from the real clock. */
    private static DocumentContext assertProblem(HttpResponse<String> response, HttpStatus status, ErrorCode code,
            String instance) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(status.value());
        assertThat(response.headers().firstValue("Content-Type"))
                .hasValueSatisfying(type -> assertThat(MediaType.parseMediaType(type)
                        .equalsTypeAndSubtype(MediaType.APPLICATION_PROBLEM_JSON)).isTrue());

        DocumentContext json = JsonPath.parse(response.body());
        assertThat(json.read("$.type", String.class)).isEqualTo("about:blank");
        assertThat(json.read("$.title", String.class)).isEqualTo(status.getReasonPhrase());
        assertThat(json.read("$.status", Integer.class)).isEqualTo(status.value());
        assertThat(json.read("$.instance", String.class)).isEqualTo(instance);
        assertThat(json.read("$.code", String.class)).isEqualTo(code.name());
        Instant timestamp = Instant.parse(json.read("$.timestamp", String.class));
        assertThat(Duration.between(timestamp, Instant.now()).abs()).isLessThan(Duration.ofMinutes(1));
        return json;
    }

    /**
     * Writes like production code: JPA through the shared EntityManager, JDBC through JdbcTemplate.
     * As a {@code @Repository}, it gets Spring's persistence exception translation, just like the
     * Spring Data repositories.
     */
    @Repository
    static class DatabaseProbe {

        @PersistenceContext
        private EntityManager entityManager;

        private final JdbcTemplate jdbc;
        private final TransactionTemplate transaction;

        DatabaseProbe(JdbcTemplate jdbc, PlatformTransactionManager transactionManager) {
            this.jdbc = jdbc;
            this.transaction = new TransactionTemplate(transactionManager);
        }

        @Transactional
        public void registerTwice(String email) {
            entityManager.persist(new User(email, "hash", "First Account", Role.STUDENT));
            entityManager.flush();
            entityManager.persist(new User(email.toUpperCase(Locale.ROOT), "hash", "Second Account", Role.STUDENT));
            entityManager.flush();
        }

        @Transactional
        public void createRoomTwice(String code) {
            entityManager.persist(room(code));
            entityManager.flush();
            entityManager.persist(room(code));
            entityManager.flush();
        }

        @Transactional
        public void createTwoSeatsWithTheSameLabel(String roomCode) {
            Room room = room(roomCode);
            entityManager.persist(room);
            entityManager.persist(new Seat(room, "A1", false, false));
            entityManager.flush();
            entityManager.persist(new Seat(room, "a1", true, true));
            entityManager.flush();
        }

        /** Two students reserve one seat for overlapping times: the seat's exclusion constraint refuses the second. */
        @Transactional
        public void reserveOneSeatTwice(String roomCode) {
            Seat seat = seatIn(roomCode);
            User first = student(roomCode, "first");
            User second = student(roomCode, "second");
            entityManager.persist(new Reservation(first, seat, at("10:00"), at("12:00")));
            entityManager.flush();
            entityManager.persist(new Reservation(second, seat, at("11:00"), at("13:00")));
            entityManager.flush();
        }

        /** One student reserves two seats for overlapping times: the student's exclusion constraint refuses the second. */
        @Transactional
        public void reserveTwoSeatsAtOnce(String roomCode) {
            Seat seat = seatIn(roomCode);
            Seat otherSeat = new Seat(seat.getRoom(), "A2", false, false);
            entityManager.persist(otherSeat);
            User student = student(roomCode, "only");
            entityManager.persist(new Reservation(student, seat, at("10:00"), at("12:00")));
            entityManager.flush();
            entityManager.persist(new Reservation(student, otherSeat, at("11:00"), at("13:00")));
            entityManager.flush();
        }

        /** A cancelled reservation set back to CONFIRMED with SQL: the lifecycle trigger refuses it. */
        @Transactional
        public void reviveACancelledReservation(String roomCode) {
            Seat seat = seatIn(roomCode);
            User student = student(roomCode, "reviver");
            Reservation reservation = new Reservation(student, seat, at("10:00"), at("12:00"));
            reservation.cancel(student, null, Instant.parse("2026-11-19T18:00:00Z"));
            entityManager.persist(reservation);
            entityManager.flush();
            jdbc.update("UPDATE reservation SET status = 'CONFIRMED', cancelled_at = NULL, cancelled_by = NULL WHERE id = ?",
                    reservation.getId());
        }

        private Seat seatIn(String roomCode) {
            Room room = room(roomCode);
            entityManager.persist(room);
            Seat seat = new Seat(room, "A1", false, false);
            entityManager.persist(seat);
            return seat;
        }

        private User student(String roomCode, String name) {
            User student = new User(name + "-" + roomCode.toLowerCase(Locale.ROOT) + "@example.com", "hash", "Probe Student",
                    Role.STUDENT);
            entityManager.persist(student);
            return student;
        }

        private static Instant at(String time) {
            return Instant.parse("2026-11-20T" + time + ":00Z");
        }

        /** Commits the room, then merges a copy read before a concurrent change. */
        public void updateRoomFromAStaleCopy(String code) {
            Long id = transaction.execute(status -> {
                Room room = room(code);
                entityManager.persist(room);
                return room.getId();
            });
            Room staleCopy = transaction.execute(status -> entityManager.find(Room.class, id));
            transaction.executeWithoutResult(status -> entityManager.find(Room.class, id).rename("Changed Meanwhile"));

            staleCopy.rename("Stale Change");
            transaction.executeWithoutResult(status -> entityManager.merge(staleCopy));
        }

        @Transactional
        public void insertRoomThatClosesBeforeItOpens(String code) {
            jdbc.update("""
                    INSERT INTO room (code, name, floor, room_type, opens_at, closes_at, created_at, updated_at)
                    VALUES (?, 'Probe Room', 1, 'QUIET', TIME '22:00', TIME '08:00', now(), now())
                    """, code);
        }

        /** A 25-character code for the VARCHAR(20) column, through JPA: SQLSTATE 22001, not a constraint. */
        @Transactional
        public void createRoomWithAnOverlongCode() {
            entityManager.persist(room("OVERLONG-" + "X".repeat(16)));
            entityManager.flush();
        }

        @Transactional
        public void addTheSameAmenityTwice(String code) {
            Room room = room(code);
            entityManager.persist(room);
            entityManager.flush();
            jdbc.update("INSERT INTO room_amenity (room_id, amenity) VALUES (?, 'WHITEBOARD')", room.getId());
            jdbc.update("INSERT INTO room_amenity (room_id, amenity) VALUES (?, 'WHITEBOARD')", room.getId());
        }

        @Transactional
        public void insertSeatForMissingRoom() {
            jdbc.update("INSERT INTO seat (room_id, label, created_at, updated_at) VALUES (?, 'A1', now(), now())",
                    Long.MAX_VALUE);
        }

        @Transactional
        public void deleteRoomThatHasSeats(String code) {
            Room room = room(code);
            entityManager.persist(room);
            entityManager.persist(new Seat(room, "A1", false, false));
            entityManager.flush();
            jdbc.update("DELETE FROM room WHERE id = ?", room.getId());
        }

        public void runBrokenQuery() {
            jdbc.queryForList("SELECT secret_column FROM no_such_table");
        }

        private static Room room(String code) {
            return new Room(code, "Probe Room", 1, RoomType.QUIET, LocalTime.of(8, 0), LocalTime.of(22, 0));
        }
    }

    /** Test-only endpoints; each one fails with a real database error. */
    @RestController
    @RequestMapping("/test/database")
    static class ProbeController {

        private final DatabaseProbe probe;

        ProbeController(DatabaseProbe probe) {
            this.probe = probe;
        }

        @PostMapping("/duplicate-email")
        void duplicateEmail(@RequestParam String email) {
            probe.registerTwice(email);
        }

        @PostMapping("/duplicate-room-code")
        void duplicateRoomCode(@RequestParam String code) {
            probe.createRoomTwice(code);
        }

        @PostMapping("/duplicate-seat-label")
        void duplicateSeatLabel(@RequestParam String code) {
            probe.createTwoSeatsWithTheSameLabel(code);
        }

        @PostMapping("/seat-already-reserved")
        void seatAlreadyReserved(@RequestParam String code) {
            probe.reserveOneSeatTwice(code);
        }

        @PostMapping("/overlapping-reservation")
        void overlappingReservation(@RequestParam String code) {
            probe.reserveTwoSeatsAtOnce(code);
        }

        @PostMapping("/revived-reservation")
        void revivedReservation(@RequestParam String code) {
            probe.reviveACancelledReservation(code);
        }

        @PostMapping("/stale-room-update")
        void staleRoomUpdate(@RequestParam String code) {
            probe.updateRoomFromAStaleCopy(code);
        }

        @PostMapping("/invalid-opening-hours")
        void invalidOpeningHours(@RequestParam String code) {
            probe.insertRoomThatClosesBeforeItOpens(code);
        }

        @PostMapping("/overlong-room-code")
        void overlongRoomCode() {
            probe.createRoomWithAnOverlongCode();
        }

        @PostMapping("/duplicate-amenity")
        void duplicateAmenity(@RequestParam String code) {
            probe.addTheSameAmenityTwice(code);
        }

        @PostMapping("/seat-without-room")
        void seatWithoutRoom() {
            probe.insertSeatForMissingRoom();
        }

        @PostMapping("/delete-room-with-seats")
        void deleteRoomWithSeats(@RequestParam String code) {
            probe.deleteRoomThatHasSeats(code);
        }

        @PostMapping("/broken-query")
        void brokenQuery() {
            probe.runBrokenQuery();
        }
    }
}

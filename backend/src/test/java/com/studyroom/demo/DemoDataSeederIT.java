package com.studyroom.demo;

import static com.studyroom.security.SecurityProbes.ADMIN_PROBE;
import static com.studyroom.security.SecurityProbes.ADMIN_SERVICE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import com.jayway.jsonpath.JsonPath;
import com.studyroom.demo.DemoCatalog.DemoAccount;
import com.studyroom.demo.DemoCatalog.DemoRoom;
import com.studyroom.room.Room;
import com.studyroom.room.Seat;
import com.studyroom.security.SecurityProbes;
import com.studyroom.support.TestcontainersConfiguration;
import com.studyroom.user.Role;
import com.studyroom.user.User;
import jakarta.persistence.EntityManager;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.Collectors;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

/**
 * Demo seeding against a real PostgreSQL container: the dataset it writes, the accounts working for
 * login and authorization, and its safety. It's idempotent, completes partial data, never changes
 * or promotes what exists, and stays correct with several seeders at once.
 *
 * <p>The tests construct the seeder themselves and call it. This context has
 * {@code app.demo.seed-enabled=true} but not the {@code dev} profile, so the application's own
 * seeder doesn't exist here: {@link #theSettingAloneDoesNotSeedOutsideTheDevProfile()}. Each test
 * starts without demo data, in a database of its own: no other test class shares this context.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "app.demo.seed-enabled=true")
@Import({TestcontainersConfiguration.class, SecurityProbes.class})
@ExtendWith(OutputCaptureExtension.class)
class DemoDataSeederIT {

    /** A test-only demo password. Real ones come from STUDYROOM_DEMO_PASSWORD. */
    private static final String DEMO_PASSWORD = "Demo-Test-Passw0rd";
    private static final List<String> DEMO_CODES = DemoCatalog.ROOMS.stream().map(DemoRoom::code).toList();
    private static final Map<String, Integer> SEATS_PER_ROOM = DemoCatalog.ROOMS.stream()
            .collect(Collectors.toMap(DemoRoom::code, room -> room.seats().size()));
    private static final SeedReport EVERYTHING_CREATED = new SeedReport(10, 0, 120, 11, 0, List.of());
    private static final SeedReport NOTHING_CREATED = new SeedReport(0, 10, 0, 0, 11, List.of());
    private static final JsonMapper JSON = JsonMapper.builder().build();

    @LocalServerPort
    private int port;

    @Autowired
    private ApplicationContext applicationContext;

    @Autowired
    private NamedParameterJdbcTemplate namedJdbc;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Autowired
    private PasswordEncoder passwordEncoder;

    @Autowired
    private Clock clock;

    @Autowired
    private EntityManager entityManager;

    private final HttpClient http = HttpClient.newHttpClient();

    private DemoDataSeeder seeder;

    @BeforeEach
    void startWithoutDemoData() {
        removeRooms(DEMO_CODES);
        jdbc.update("DELETE FROM app_user WHERE email LIKE '%@example.test'");
        seeder = newSeeder();
    }

    // ---- The dataset ----

    @Test
    void anEmptyDatabaseGetsTenRoomsWith120SeatsAndElevenAccounts() {
        assertThat(seeder.seed()).isEqualTo(EVERYTHING_CREATED);

        assertThat(count("SELECT count(*) FROM room")).isEqualTo(10);
        assertThat(count("SELECT count(*) FROM seat")).isEqualTo(120);
        assertThat(count("SELECT count(*) FROM room_amenity")).isEqualTo(12);
        assertThat(count("SELECT count(*) FROM app_user WHERE email LIKE '%@example.test'")).isEqualTo(11);
    }

    @Test
    void roomTypesSeatCountsAndFloorsAreAsSpecified() {
        seeder.seed();

        assertThat(seatsPerRoom()).isEqualTo(Map.of(
                "Q01", 20, "Q02", 16, "Q03", 16, "Q04", 12, "G01", 6, "G02", 6, "G03", 8, "G04", 8, "C01", 14, "C02", 14));
        assertThat(jdbc.queryForList("""
                        SELECT r.room_type, count(DISTINCT r.id) AS rooms, count(s.id) AS seats
                        FROM room r JOIN seat s ON s.room_id = r.id GROUP BY r.room_type ORDER BY r.room_type
                        """))
                .extracting(row -> row.get("room_type"), row -> ((Number) row.get("rooms")).intValue(),
                        row -> ((Number) row.get("seats")).intValue())
                .containsExactly(tuple("COMPUTER", 2, 28), tuple("GROUP", 4, 28), tuple("QUIET", 4, 64));
        assertThat(jdbc.queryForList("SELECT DISTINCT floor FROM room ORDER BY floor", Integer.class)).containsExactly(1, 2, 3);
    }

    @Test
    void roomsSeatsAndAmenitiesLoadThroughTheJpaMappingsExactlyAsDefined() {
        seeder.seed();

        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            List<Room> rooms = entityManager.createQuery("select r from Room r order by r.code", Room.class).getResultList();
            assertThat(rooms).extracting(Room::getCode).containsExactlyInAnyOrderElementsOf(DEMO_CODES);
            for (Room room : rooms) {
                DemoRoom demo = demoRoom(room.getCode());
                assertThat(room.getName()).isEqualTo(demo.name());
                assertThat(room.getFloor()).isEqualTo(demo.floor());
                assertThat(room.getType()).isEqualTo(demo.type());
                assertThat(room.getDescription()).isEqualTo(demo.description());
                assertThat(room.getOpensAt()).isEqualTo(demo.opensAt());
                assertThat(room.getClosesAt()).isEqualTo(demo.closesAt());
                assertThat(room.getAmenities()).isEqualTo(demo.amenities());
                assertThat(room.isActive()).isTrue();
                assertThat(room.getVersion()).isZero();
                assertThat(room.getCreatedAt()).isEqualTo(room.getUpdatedAt()).isNotNull();

                List<Seat> seats = entityManager.createQuery("select s from Seat s where s.room = :room", Seat.class)
                        .setParameter("room", room).getResultList();
                assertThat(seats).allSatisfy(seat -> {
                    assertThat(seat.getRoomId()).isEqualTo(room.getId());
                    assertThat(seat.isActive()).isTrue();
                });
                assertThat(seats).extracting(Seat::getLabel, Seat::hasPowerOutlet, Seat::isNearWindow)
                        .containsExactlyInAnyOrderElementsOf(demo.seats().stream()
                                .map(seat -> tuple(seat.label(), seat.powerOutlet(), seat.nearWindow())).toList());
            }
        });
    }

    @Test
    void oneAdministratorAndTenStudentsLoadThroughTheJpaMapping() {
        seeder.seed();

        List<User> accounts = entityManager
                .createQuery("select u from User u where u.email like '%@example.test' order by u.email", User.class)
                .getResultList();

        assertThat(accounts).extracting(User::getEmail, User::getFullName, User::getRole, User::isEnabled)
                .containsExactlyElementsOf(DemoCatalog.ACCOUNTS.stream()
                        .map(account -> tuple(account.email(), account.fullName(), account.role(), true)).toList());
        assertThat(accounts).filteredOn(account -> account.getRole() == Role.ADMIN).hasSize(1);
        assertThat(accounts).filteredOn(account -> account.getRole() == Role.STUDENT).hasSize(10);
    }

    @Test
    void demoPasswordsAreStoredAsDistinctBcryptHashes() {
        seeder.seed();

        List<String> hashes = jdbc.queryForList("SELECT password_hash FROM app_user WHERE email LIKE '%@example.test'", String.class);

        assertThat(hashes).hasSize(11).doesNotHaveDuplicates().allSatisfy(hash -> {
            assertThat(hash).startsWith("$2a$10$").hasSize(60).doesNotContain(DEMO_PASSWORD);
            assertThat(passwordEncoder.matches(DEMO_PASSWORD, hash)).isTrue();
        });
    }

    // ---- Logging in ----

    @Test
    void everyDemoAccountLogsInAndGetsItsRole() throws Exception {
        seeder.seed();

        for (DemoAccount account : DemoCatalog.ACCOUNTS) {
            String token = token(account.email(), DEMO_PASSWORD);
            HttpResponse<String> me = get("/api/v1/users/me", token);
            assertThat(me.statusCode()).isEqualTo(200);
            assertThat(JsonPath.parse(me.body()).read("$.role", String.class)).isEqualTo(account.role().name());
        }
        assertThat(login("student01@example.test", "Wrong-Passw0rd").statusCode()).isEqualTo(401);
    }

    @Test
    void theAdministratorHasAdminAccessAndStudentsDoNot() throws Exception {
        seeder.seed();
        String admin = token("admin@example.test", DEMO_PASSWORD);
        String student = token("student01@example.test", DEMO_PASSWORD);

        assertThat(get(ADMIN_PROBE, admin).statusCode()).isEqualTo(200);
        assertThat(get(ADMIN_SERVICE, admin).statusCode()).isEqualTo(200);
        assertThat(get("/actuator/env", admin).statusCode()).as("past the ADMIN rule, but not exposed").isEqualTo(404);
        assertThat(get(ADMIN_PROBE, student).statusCode()).isEqualTo(403);
        assertThat(get(ADMIN_SERVICE, student).statusCode()).isEqualTo(403);
        assertThat(get("/actuator/env", student).statusCode()).isEqualTo(403);
    }

    // ---- Idempotent and conservative ----

    @Test
    void seedingAgainChangesNothing() {
        seeder.seed();
        Map<String, List<Map<String, Object>>> before = snapshot();

        assertThat(seeder.seed()).isEqualTo(NOTHING_CREATED);
        assertThat(seeder.seed()).isEqualTo(NOTHING_CREATED);

        assertThat(snapshot()).isEqualTo(before);
    }

    @Test
    void recordsChangedAfterSeedingAndUnrelatedRecordsStayAsTheyAre() throws Exception {
        seeder.seed();
        // What people do afterwards: a student changes their password and name, an administrator
        // disables an account, retires a seat and renames a room, and someone unrelated registers.
        jdbc.update("UPDATE app_user SET password_hash = ?, full_name = 'Ava T.' WHERE email = 'student01@example.test'",
                passwordEncoder.encode("Changed-Passw0rd"));
        jdbc.update("UPDATE app_user SET enabled = FALSE WHERE email = 'student02@example.test'");
        jdbc.update("UPDATE seat SET active = FALSE WHERE label = 'A1' AND room_id = (SELECT id FROM room WHERE code = 'Q01')");
        jdbc.update("UPDATE room SET name = 'Renamed Reading Room' WHERE code = 'Q02'");
        String unrelated = "someone-" + UUID.randomUUID() + "@example.com";
        assertThat(register(unrelated, "Unrelated-Passw0rd", "Someone Else").statusCode()).isEqualTo(201);
        Map<String, List<Map<String, Object>>> before = snapshot();

        assertThat(seeder.seed()).isEqualTo(NOTHING_CREATED);

        assertThat(snapshot()).isEqualTo(before);
        assertThat(login("student01@example.test", "Changed-Passw0rd").statusCode()).isEqualTo(200);
        assertThat(login("student01@example.test", DEMO_PASSWORD).statusCode()).isEqualTo(401);
        assertThat(login("student02@example.test", DEMO_PASSWORD).statusCode()).as("still disabled").isEqualTo(401);
    }

    @Test
    void partialDemoDataIsCompletedAndWhatExistsKeepsItsIdentity() {
        seeder.seed();
        removeRooms(List.of("G02", "C01", "Q04"));
        jdbc.update("DELETE FROM app_user WHERE email IN ('admin@example.test', 'student03@example.test', 'student07@example.test')");
        Map<String, Long> roomsBefore = ids("SELECT code AS key, id FROM room");
        Map<String, Long> accountsBefore = ids("SELECT email AS key, id FROM app_user WHERE email LIKE '%@example.test'");

        assertThat(seeder.seed()).isEqualTo(new SeedReport(3, 7, 6 + 14 + 12, 3, 8, List.of()));

        assertThat(seatsPerRoom()).isEqualTo(SEATS_PER_ROOM);
        assertThat(ids("SELECT code AS key, id FROM room")).hasSize(10).containsAllEntriesOf(roomsBefore);
        assertThat(ids("SELECT email AS key, id FROM app_user WHERE email LIKE '%@example.test'"))
                .hasSize(11).containsAllEntriesOf(accountsBefore);
    }

    @Test
    void aRoomWhoseCodeIsTakenIsLeftAloneAndReported(CapturedOutput output) {
        jdbc.update("""
                INSERT INTO room (code, name, floor, room_type, opens_at, closes_at, created_at, updated_at)
                VALUES ('Q01', 'Someone Else''s Room', 4, 'GROUP', TIME '10:00', TIME '12:00', now(), now())
                """);
        jdbc.update("""
                INSERT INTO seat (room_id, label, created_at, updated_at)
                SELECT id, label, now(), now() FROM room, (VALUES ('X1'), ('X2')) AS labels (label) WHERE code = 'Q01'
                """);
        List<Map<String, Object>> takenBefore = roomRows("Q01");

        SeedReport report = seeder.seed();

        String conflict = "room Q01 already exists as a GROUP room with 2 seats, not the demo's QUIET room with 20: left unchanged";
        assertThat(report).isEqualTo(new SeedReport(9, 1, 100, 11, 0, List.of(conflict)));
        assertThat(roomRows("Q01")).isEqualTo(takenBefore);
        assertThat(count("SELECT count(*) FROM room")).isEqualTo(10);
        assertThat(count("SELECT count(*) FROM seat")).isEqualTo(102);
        assertThat(output.getAll()).contains("WARN").contains(conflict);
    }

    @Test
    void anAccountThatAlreadyUsesTheAdminAddressIsNeverPromoted() throws Exception {
        // Someone registered the administrator's demo address first, through the public API.
        assertThat(register("admin@example.test", "Attacker-Passw0rd", "Mallory").statusCode()).isEqualTo(201);
        Map<String, Object> before = jdbc.queryForMap("SELECT * FROM app_user WHERE email = 'admin@example.test'");

        SeedReport report = seeder.seed();

        assertThat(report).isEqualTo(new SeedReport(10, 0, 120, 10, 1, List.of(
                "account admin@example.test already exists as a STUDENT, not the demo's ADMIN: left unchanged, never promoted")));
        assertThat(jdbc.queryForMap("SELECT * FROM app_user WHERE email = 'admin@example.test'")).isEqualTo(before);
        assertThat(count("SELECT count(*) FROM app_user WHERE role = 'ADMIN'")).isZero();
        assertThat(login("admin@example.test", DEMO_PASSWORD).statusCode()).isEqualTo(401);
        assertThat(get(ADMIN_PROBE, token("admin@example.test", "Attacker-Passw0rd")).statusCode()).isEqualTo(403);
    }

    @Test
    void seedersRunningAtTheSameTimeCreateEveryRecordOnce() throws Exception {
        int seeders = 3;
        CountDownLatch ready = new CountDownLatch(seeders);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<SeedReport>> runs = new ArrayList<>();

        try (ExecutorService pool = Executors.newFixedThreadPool(seeders)) {
            for (int i = 0; i < seeders; i++) {
                DemoDataSeeder concurrentSeeder = newSeeder();
                runs.add(pool.submit(() -> {
                    ready.countDown();
                    start.await();
                    return concurrentSeeder.seed();
                }));
            }
            ready.await();
            start.countDown();
        }

        List<SeedReport> reports = new ArrayList<>();
        for (Future<SeedReport> run : runs) {
            reports.add(run.get());
        }
        assertThat(reports.stream().mapToInt(SeedReport::roomsCreated).sum()).isEqualTo(10);
        assertThat(reports.stream().mapToInt(SeedReport::seatsCreated).sum()).isEqualTo(120);
        assertThat(reports.stream().mapToInt(SeedReport::accountsCreated).sum()).isEqualTo(11);
        assertThat(reports).allSatisfy(report -> assertThat(report.conflicts()).isEmpty());
        assertThat(seatsPerRoom()).isEqualTo(SEATS_PER_ROOM);
        assertThat(count("SELECT count(*) FROM app_user WHERE email LIKE '%@example.test'")).isEqualTo(11);
    }

    // ---- Only on purpose, only in development ----

    @Test
    void theSettingAloneDoesNotSeedOutsideTheDevProfile() {
        // This context sets app.demo.seed-enabled=true, but the dev profile isn't active.
        assertThat(applicationContext.getEnvironment().getProperty("app.demo.seed-enabled")).isEqualTo("true");
        assertThat(applicationContext.getEnvironment().getActiveProfiles()).doesNotContain("dev");
        assertThat(applicationContext.getBeanNamesForType(DemoDataSeeder.class)).isEmpty();
    }

    @Test
    void theStartupRunSeedsAndLogsASummaryWithoutThePassword(CapturedOutput output) throws Exception {
        seeder.run(new DefaultApplicationArguments());

        assertThat(seatsPerRoom()).isEqualTo(SEATS_PER_ROOM);
        assertThat(token("admin@example.test", DEMO_PASSWORD)).isNotBlank();
        assertThat(output.getAll())
                .contains("Demo data: 10 of 10 rooms created with 120 seats (0 already present); "
                        + "11 of 11 accounts created (0 already present)")
                .doesNotContain(DEMO_PASSWORD, "$2a$");
    }

    // ---- Helpers ----

    private DemoDataSeeder newSeeder() {
        return new DemoDataSeeder(namedJdbc, transactionManager, passwordEncoder, clock, DEMO_PASSWORD);
    }

    private void removeRooms(List<String> codes) {
        Map<String, Object> parameters = Map.of("codes", codes);
        namedJdbc.update("DELETE FROM seat WHERE room_id IN (SELECT id FROM room WHERE code IN (:codes))", parameters);
        namedJdbc.update("DELETE FROM room_amenity WHERE room_id IN (SELECT id FROM room WHERE code IN (:codes))", parameters);
        namedJdbc.update("DELETE FROM room WHERE code IN (:codes)", parameters);
    }

    private DemoRoom demoRoom(String code) {
        return DemoCatalog.ROOMS.stream().filter(room -> room.code().equals(code)).findFirst().orElseThrow();
    }

    private int count(String sql) {
        return jdbc.queryForObject(sql, Integer.class);
    }

    /** Seats by room code, for every room in the database. */
    private Map<String, Integer> seatsPerRoom() {
        return jdbc.queryForList("SELECT r.code, count(s.id) AS seats FROM room r LEFT JOIN seat s ON s.room_id = r.id GROUP BY r.code")
                .stream().collect(Collectors.toMap(row -> (String) row.get("code"), row -> ((Number) row.get("seats")).intValue()));
    }

    private Map<String, Long> ids(String sql) {
        return jdbc.queryForList(sql).stream()
                .collect(Collectors.toMap(row -> (String) row.get("key"), row -> ((Number) row.get("id")).longValue()));
    }

    private List<Map<String, Object>> roomRows(String code) {
        return jdbc.queryForList("""
                SELECT r.*, s.id AS seat_id, s.label, s.active AS seat_active
                FROM room r LEFT JOIN seat s ON s.room_id = r.id WHERE r.code = ? ORDER BY s.id
                """, code);
    }

    /** Every row of the four tables the seeder writes: a run that changes nothing leaves it equal. */
    private Map<String, List<Map<String, Object>>> snapshot() {
        return Map.of(
                "room", jdbc.queryForList("SELECT * FROM room ORDER BY id"),
                "seat", jdbc.queryForList("SELECT * FROM seat ORDER BY id"),
                "room_amenity", jdbc.queryForList("SELECT * FROM room_amenity ORDER BY room_id, amenity"),
                "app_user", jdbc.queryForList("SELECT * FROM app_user ORDER BY id"));
    }

    /** Logs in and returns the access token; the login must succeed. */
    private String token(String email, String password) throws Exception {
        HttpResponse<String> response = login(email, password);
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        return JsonPath.parse(response.body()).read("$.accessToken", String.class);
    }

    private HttpResponse<String> login(String email, String password) throws Exception {
        return post("/api/v1/auth/login", Map.of("email", email, "password", password));
    }

    private HttpResponse<String> register(String email, String password, String fullName) throws Exception {
        return post("/api/v1/auth/register", Map.of("email", email, "password", password, "fullName", fullName));
    }

    private HttpResponse<String> post(String path, Map<String, String> body) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)))
                .build();
        return http.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> get(String path, String accessToken) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + accessToken)
                .GET()
                .build();
        return http.send(request, HttpResponse.BodyHandlers.ofString());
    }
}

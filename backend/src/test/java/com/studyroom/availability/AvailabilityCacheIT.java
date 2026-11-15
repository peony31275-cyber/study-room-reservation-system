package com.studyroom.availability;

import static com.studyroom.support.BookingFixture.MAIN;
import static com.studyroom.support.BookingFixture.SPARE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.jayway.jsonpath.DocumentContext;
import com.jayway.jsonpath.JsonPath;
import com.studyroom.reservation.SeatOccupancyChanged;
import com.studyroom.reservation.TestLifecycle;
import com.studyroom.room.RoomChanged;
import com.studyroom.security.TokenService;
import com.studyroom.support.ApiClient.Reply;
import com.studyroom.support.BookingApi;
import com.studyroom.support.BookingFixture;
import com.studyroom.support.BookingFixture.Catalog;
import com.studyroom.support.CachedBookingApiTest;
import com.studyroom.support.SqlStatementRecorder;
import com.studyroom.user.TestUsers;
import com.studyroom.user.TestUsers.TestUser;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.ApplicationContext;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The availability cache against real Redis and PostgreSQL, over real HTTP: a miss reads PostgreSQL
 * and is stored with the configured TTL, which Redis enforces; a hit reads no SQL; equal instants
 * share an answer whatever their offsets, and different intervals never do; every change the
 * application commits (booking, cancellation, no-show, completion, room and seat changes) invalidates
 * its room at once and no other room, while a change that's refused or rolled back invalidates
 * nothing; PostgreSQL decides every booking whatever the cache says; authentication comes first; and
 * the cache holds only the room and seat details any signed-in user may see.
 *
 * <p>The races (a miss against a concurrent booking, concurrent misses) are
 * {@code AvailabilityCacheRaceIT}'s; several instances, {@code MultiInstanceCacheIT}'s; Redis
 * failing, {@code RedisOutageIT}'s.
 */
@CachedBookingApiTest
class AvailabilityCacheIT {

    @LocalServerPort
    private int port;

    @Autowired
    private BookingFixture fixture;

    @Autowired
    private TestUsers testUsers;

    @Autowired
    private TokenService tokens;

    @Autowired
    private AvailabilityService service;

    @Autowired
    private StringRedisTemplate redis;

    @Autowired
    private MeterRegistry meters;

    @Autowired
    private ApplicationContext context;

    @Autowired
    private ApplicationEventPublisher events;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Autowired
    private JdbcTemplate jdbc;

    private BookingApi api;
    private Catalog catalog;
    private TestUser student;
    private TestUser admin;
    private long main;
    private Instant ten;
    private Instant noon;

    @BeforeEach
    void startFromTheCatalog() {
        catalog = fixture.reset();
        api = new BookingApi(port, tokens, fixture);
        student = testUsers.student();
        admin = testUsers.admin();
        main = catalog.room(MAIN);
        ten = fixture.at(1, "10:00");
        noon = fixture.at(1, "12:00");
    }

    // ---- Misses, hits and expiry ----

    @Test
    void aFirstLookupReadsPostgresAndIsStoredTheSameLookupThenReadsNoSqlAtAll() {
        Lookups before = lookups();
        long queries = timed(AvailabilityQuery.QUERIES_METRIC);

        List<String> missed = SqlStatementRecorder.record(() -> service.findAvailableSeats(main, ten, noon));
        List<String> hit = SqlStatementRecorder.record(() -> service.findAvailableSeats(main, ten, noon));

        assertThat(missed).as("the miss: the room, its seats, the taken seats").hasSize(3);
        assertThat(hit).as("the hit").isEmpty();
        assertThat(lookups().minus(before)).isEqualTo(new Lookups(1, 1, 0, 0));
        assertThat(timed(AvailabilityQuery.QUERIES_METRIC) - queries).as("availability queries that reached PostgreSQL")
                .isEqualTo(1);
        assertThat(service.findAvailableSeats(main, ten, noon)).isEqualTo(service.findAvailableSeats(main, ten, noon));

        String entry = AvailabilityCache.entryKey(main, ten, noon);
        assertThat(redis.getExpire(entry, TimeUnit.MILLISECONDS)).as("the TTL Redis enforces: 15s, as configured")
                .isBetween(10_000L, 15_000L);
        assertThat(redis.getExpire(AvailabilityCache.generationKey(main), TimeUnit.SECONDS))
                .as("the room's generation: a day").isBetween(86_000L, 86_400L);
    }

    @Test
    void anAnswerRedisExpiredIsAMissAndPostgresAnswersAgain() {
        service.findAvailableSeats(main, ten, noon);
        String entry = AvailabilityCache.entryKey(main, ten, noon);
        // The TTL running out, sooner: Redis drops the entry itself.
        redis.expire(entry, Duration.ofMillis(1));
        await().atMost(5, TimeUnit.SECONDS).until(() -> !Boolean.TRUE.equals(redis.hasKey(entry)));
        Lookups before = lookups();

        List<String> statements = SqlStatementRecorder.record(() -> service.findAvailableSeats(main, ten, noon));

        assertThat(statements).hasSize(3);
        assertThat(lookups().minus(before)).isEqualTo(new Lookups(0, 1, 0, 0));
        assertThat(redis.hasKey(entry)).as("stored again").isTrue();
    }

    @Test
    void equalInstantsWrittenWithDifferentOffsetsShareOneAnswer() {
        Lookups before = lookups();
        List<String> bodies = new ArrayList<>();
        for (String offset : List.of("library", "Z", "+05:30", "-12:00")) {
            bodies.add(availability(student, main, format(ten, offset), format(noon, offset)).expect(200).jsonString());
        }

        assertThat(bodies).as("one answer, its times in UTC").containsOnly(bodies.getFirst());
        assertThat(JsonPath.parse(bodies.getFirst()).read("$.startTime", String.class)).isEqualTo(ten.toString());
        assertThat(lookups().minus(before)).as("one miss, then hits").isEqualTo(new Lookups(3, 1, 0, 0));
    }

    @Test
    void differentIntervalsAreCachedApartAndOneBookingInvalidatesThemAll() {
        Instant eleven = fixture.at(1, "11:00");
        assertThat(free(main, ten, noon)).contains("M1");
        assertThat(free(main, ten, eleven)).contains("M1");
        assertThat(free(main, eleven, noon)).contains("M1");

        api.booked(testUsers.student(), seat("M1"), eleven, noon);
        Lookups before = lookups();

        assertThat(free(main, ten, noon)).doesNotContain("M1");
        assertThat(free(main, ten, eleven)).as("doesn't overlap the booking").contains("M1");
        assertThat(free(main, eleven, noon)).doesNotContain("M1");
        assertThat(lookups().minus(before)).as("every interval of the room invalidated").isEqualTo(new Lookups(0, 3, 0, 0));
        assertThat(free(main, ten, eleven)).contains("M1");
        assertThat(lookups().minus(before).hits()).isEqualTo(1);
    }

    // ---- Invalidation, after every committed change ----

    @Test
    void aBookingInvalidatesItsRoomAtOnceAndNoOtherRoom() {
        long spare = catalog.room(SPARE);
        assertThat(free(main, ten, noon)).contains("M1");
        assertThat(free(spare, ten, noon)).contains("S1");
        String spareGeneration = generation(spare);
        double bookings = invalidations("booking", "done");
        long afterCommit = timed(AvailabilityInvalidation.AFTER_COMMIT_METRIC);

        api.booked(testUsers.student(), seat("M1"), ten, noon);
        assertThat(timed(AvailabilityInvalidation.AFTER_COMMIT_METRIC) - afterCommit)
                .as("one after-commit invalidation, timed, before the booking's response").isEqualTo(1);
        Lookups before = lookups();

        assertThat(free(main, ten, noon)).doesNotContain("M1");
        assertThat(free(spare, ten, noon)).contains("S1");
        assertThat(lookups().minus(before)).as("the booked room misses, the other one hits")
                .isEqualTo(new Lookups(1, 1, 0, 0));
        assertThat(generation(spare)).isEqualTo(spareGeneration);
        assertThat(invalidations("booking", "done") - bookings).isEqualTo(1);
    }

    @Test
    void aCancellationByItsOwnerOrByAnAdministratorInvalidatesTheRoom() {
        TestUser owner = testUsers.student();
        long mine = api.booked(owner, seat("M1"), ten, noon);
        long other = api.booked(testUsers.student(), seat("M2"), ten, noon);
        assertThat(free(main, ten, noon)).doesNotContain("M1", "M2");
        double cancellations = invalidations("cancellation", "done");

        api.cancel(owner, mine).expect(200);
        assertThat(free(main, ten, noon)).contains("M1").doesNotContain("M2");

        api.adminCancel(admin, other, "Maintenance").expect(200);
        assertThat(free(main, ten, noon)).contains("M1", "M2");
        assertThat(invalidations("cancellation", "done") - cancellations).isEqualTo(2);
    }

    @Test
    void aNoShowRecordedByTheLifecycleJobFreesTheRestOfItsTimeAtOnce() {
        // Since 07:00 (the clock reads 07:30), not checked in to: due as a no-show since 07:15.
        fixture.insertReservation(testUsers.student().id(), seat("M1"), fixture.at(0, "07:00"), fixture.at(0, "10:00"),
                "CONFIRMED");
        Instant eight = fixture.at(0, "08:00");
        Instant nine = fixture.at(0, "09:00");
        assertThat(free(main, eight, nine)).doesNotContain("M1");
        assertThat(free(main, eight, nine)).as("cached: still taken").doesNotContain("M1");
        double noShows = invalidations("no-show", "done");

        TestLifecycle.runAt(context, fixture.clock().instant());

        assertThat(free(main, eight, nine)).contains("M1");
        assertThat(invalidations("no-show", "done") - noShows).isEqualTo(1);
    }

    @Test
    void aCompletionInvalidatesTooThoughNoAnswerAboutTheFutureChanges() {
        // Checked in from 07:00 to 07:30, which is now: due to be completed.
        fixture.insertReservation(testUsers.student().id(), seat("M1"), fixture.at(0, "07:00"), fixture.at(0, "07:30"),
                "CHECKED_IN");
        Instant eight = fixture.at(0, "08:00");
        Instant nine = fixture.at(0, "09:00");
        List<String> before = free(main, eight, nine);
        String generation = generation(main);
        double completions = invalidations("completion", "done");

        TestLifecycle.runAt(context, fixture.clock().instant());

        assertThat(invalidations("completion", "done") - completions).isEqualTo(1);
        assertThat(generation(main)).isNotEqualTo(generation);
        assertThat(free(main, eight, nine)).isEqualTo(before).contains("M1");
    }

    @Test
    void deactivatingARoomHidesItsCachedAnswersAndReactivatingItShowsItsCurrentSeats() {
        long spare = catalog.room(SPARE);
        assertThat(api.availability(student, spare, ten, noon).expect(200).read("$.activeSeats", Integer.class)).isEqualTo(4);
        double rooms = invalidations("room", "done");

        api.deactivateRoom(admin, spare, version("room", spare)).expect(200);
        api.availability(student, spare, ten, noon).problem(404, "RESOURCE_NOT_FOUND");

        api.client().patch("/api/v1/admin/rooms/" + spare + "/status", api.token(admin),
                Map.of("active", true, "version", version("room", spare))).expect(200);
        DocumentContext again = api.availability(student, spare, ten, noon).expect(200);
        assertThat(again.read("$.availableSeats[*].label", List.class)).containsExactly("S1", "S2", "S3", "S4");
        assertThat(invalidations("room", "done") - rooms).isEqualTo(2);
    }

    @Test
    void retiringASeatOrPuttingItBackChangesTheCachedAnswerAtOnce() {
        assertThat(free(main, ten, noon)).contains("M8");
        double seats = invalidations("seat", "done");

        api.retireSeat(admin, seat("M8"), version("seat", seat("M8"))).expect(200);
        DocumentContext retired = api.availability(student, main, ten, noon).expect(200);
        assertThat(retired.read("$.availableSeats[*].label", List.class)).doesNotContain("M8");
        assertThat(retired.read("$.activeSeats", Integer.class)).isEqualTo(7);

        api.client().patch("/api/v1/admin/seats/" + seat("M8"), api.token(admin),
                Map.of("active", true, "version", version("seat", seat("M8")))).expect(200);
        assertThat(free(main, ten, noon)).contains("M8");
        assertThat(invalidations("seat", "done") - seats).isEqualTo(2);
    }

    @Test
    void newSeatsAndAChangedSeatShowAtOnce() {
        assertThat(free(main, ten, noon)).containsExactly("M1", "M2", "M3", "M4", "M5", "M6", "M7", "M8");

        api.client().post("/api/v1/admin/rooms/" + main + "/seats", api.token(admin),
                Map.of("seats", List.of(Map.of("label", "M10", "hasPowerOutlet", true)))).expect(201);
        assertThat(free(main, ten, noon)).containsExactly("M1", "M2", "M3", "M4", "M5", "M6", "M7", "M8", "M10");

        api.client().patch("/api/v1/admin/seats/" + seat("M1"), api.token(admin),
                Map.of("label", "M11", "nearWindow", false, "version", version("seat", seat("M1")))).expect(200);
        DocumentContext changed = api.availability(student, main, ten, noon).expect(200);
        assertThat(changed.read("$.availableSeats[*].label", List.class))
                .containsExactly("M2", "M3", "M4", "M5", "M6", "M7", "M8", "M10", "M11");
        assertThat(changed.read("$.availableSeats[?(@.label == 'M11')].nearWindow", List.class)).containsExactly(false);
    }

    @Test
    void aRoomsNewNameAndNewOpeningHoursApplyAtOnce() {
        assertThat(api.availability(student, main, ten, noon).expect(200).read("$.roomName", String.class))
                .isEqualTo("Room " + MAIN);

        api.client().patch("/api/v1/admin/rooms/" + main, api.token(admin),
                Map.of("name", "Renamed Reading Room", "version", version("room", main))).expect(200);
        assertThat(api.availability(student, main, ten, noon).expect(200).read("$.roomName", String.class))
                .isEqualTo("Renamed Reading Room");

        api.client().patch("/api/v1/admin/rooms/" + main, api.token(admin), Map.of("openingHours",
                Map.of("opensAt", "11:00", "closesAt", "22:00"), "version", version("room", main))).expect(200);
        api.availability(student, main, ten, noon).problem(400, "OUTSIDE_OPENING_HOURS");
    }

    @Test
    void aChangeThatIsRefusedOrRolledBackInvalidatesNothing() {
        api.booked(testUsers.student(), seat("M1"), ten, noon);
        free(main, ten, noon);
        String generation = generation(main);
        double invalidated = allInvalidations();
        Lookups before = lookups();

        // A booking the exclusion constraint refuses, rolled back.
        api.book(testUsers.student(), seat("M1"), ten, noon).problem(409, "SEAT_ALREADY_RESERVED");
        // A seat change based on a stale version.
        api.client().patch("/api/v1/admin/seats/" + seat("M2"), api.token(admin), Map.of("label", "MX", "version", 99))
                .problem(409, "OPTIMISTIC_LOCK_CONFLICT");
        // A deactivation a reservation blocks.
        api.deactivateRoom(admin, main, version("room", main)).problem(409, "ROOM_HAS_ACTIVE_RESERVATIONS");
        // Announcements in a transaction that rolls back.
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            events.publishEvent(new RoomChanged(main, RoomChanged.Scope.ROOM));
            events.publishEvent(new SeatOccupancyChanged(Set.of(main), SeatOccupancyChanged.Cause.BOOKING));
            status.setRollbackOnly();
        });

        assertThat(generation(main)).isEqualTo(generation);
        assertThat(allInvalidations()).isEqualTo(invalidated);
        assertThat(free(main, ten, noon)).doesNotContain("M1");
        assertThat(lookups().minus(before)).as("still cached").isEqualTo(new Lookups(1, 0, 0, 0));

        // The same announcement, committed: the control.
        new TransactionTemplate(transactionManager).executeWithoutResult(status ->
                events.publishEvent(new RoomChanged(main, RoomChanged.Scope.ROOM)));
        assertThat(generation(main)).isNotEqualTo(generation);
    }

    @Test
    void theInvalidationWaitsForTheCommitsConnectionToBeReleasedYetIsDoneWhenTheCommitReturns() {
        free(main, ten, noon);
        String generation = generation(main);
        List<String> seen = new ArrayList<>();

        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            events.publishEvent(new RoomChanged(main, RoomChanged.Scope.ROOM));
            // A completion callback that runs after the listener's, while the transaction still holds its connection.
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCompletion(int completion) {
                    seen.add(generation.equals(generation(main)) ? "not invalidated yet" : "invalidated");
                }
            });
        });

        assertThat(seen).as("during the commit's completion callbacks").containsExactly("not invalidated yet");
        assertThat(generation(main)).as("once the commit has returned").isNotEqualTo(generation);
    }

    @Test
    void aLostGenerationNeverBringsAnOldAnswerBackItCostsAMiss() {
        assertThat(free(main, ten, noon)).contains("M1");
        // A booking made outside the application, so nothing invalidates it, then the generation key is
        // gone, as if Redis had evicted it.
        fixture.insertReservation(testUsers.student().id(), seat("M1"), ten, noon, "CONFIRMED");
        redis.delete(AvailabilityCache.generationKey(main));
        Lookups before = lookups();

        assertThat(free(main, ten, noon)).doesNotContain("M1");
        assertThat(lookups().minus(before)).isEqualTo(new Lookups(0, 1, 0, 0));
        assertThat(generation(main)).as("a new one, started by the lookup").isNotNull();
    }

    @Test
    void anUnreadableEntryIsAMissAndIsReplaced() {
        free(main, ten, noon);
        String entry = AvailabilityCache.entryKey(main, ten, noon);
        redis.opsForValue().set(entry, "{\"generation\":\"" + generation(main) + "\",\"availability\":\"damaged\"}");
        double decodeErrors = count("studyroom.cache.errors", "operation", "decode");
        Lookups before = lookups();

        assertThat(free(main, ten, noon)).hasSize(8);
        assertThat(free(main, ten, noon)).hasSize(8);

        assertThat(count("studyroom.cache.errors", "operation", "decode") - decodeErrors).isEqualTo(1);
        assertThat(lookups().minus(before)).as("a miss, then the replaced entry hits").isEqualTo(new Lookups(1, 1, 0, 0));
    }

    // ---- PostgreSQL decides ----

    @Test
    void postgresDecidesEveryBookingWhateverTheCacheSays() {
        assertThat(free(main, ten, noon)).contains("M1", "M2");
        // Changes made outside the application, so nothing invalidates the cache: it's stale on purpose.
        fixture.insertReservation(testUsers.student().id(), seat("M1"), ten, noon, "CONFIRMED");
        assertThat(free(main, ten, noon)).as("the cache, stale").contains("M1");

        api.book(student, seat("M1"), ten, noon).problem(409, "SEAT_ALREADY_RESERVED");

        long taken = api.booked(testUsers.student(), seat("M2"), ten, noon);
        assertThat(free(main, ten, noon)).doesNotContain("M2");
        jdbc.update("UPDATE reservation SET status = 'CANCELLED', cancelled_at = updated_at, cancelled_by = user_id "
                + "WHERE id = ?", taken);
        assertThat(free(main, ten, noon)).as("the cache, stale").doesNotContain("M2");

        api.book(student, seat("M2"), ten, noon).expect(201);
    }

    // ---- Security and what's stored ----

    @Test
    void authenticationComesFirstACachedAnswerReachesSignedInActiveAccountsOnly() {
        free(main, ten, noon);
        TestUser disabled = testUsers.student();
        String disabledToken = api.token(disabled);
        testUsers.disable(disabled);
        Lookups before = lookups();
        String path = "/api/v1/rooms/" + main + "/availability?startTime=" + BookingApi.encode(fixture.iso(ten))
                + "&endTime=" + BookingApi.encode(fixture.iso(noon));

        api.client().get(path, null).problem(401, "AUTHENTICATION_REQUIRED");
        api.client().get(path, "not-a-token").problem(401, "INVALID_ACCESS_TOKEN");
        Reply refused = api.client().get(path, disabledToken);

        refused.problem(401, "INVALID_ACCESS_TOKEN");
        assertThat(refused.body()).doesNotContain("availableSeats", "M1");
        assertThat(lookups().minus(before)).as("no lookup reached the cache").isEqualTo(new Lookups(0, 0, 0, 0));
    }

    @Test
    void theCacheHoldsRoomAndSeatDetailsOnlyUnderKeysOfRoomsAndInstants() {
        TestUser booker = testUsers.student();
        long reservation = api.booked(booker, seat("M1"), ten, noon);
        free(main, ten, noon);
        free(catalog.room(SPARE), ten, noon);

        List<String> keys = new ArrayList<>();
        try (var cursor = redis.scan(ScanOptions.scanOptions().match("*").count(1000).build())) {
            cursor.forEachRemaining(keys::add);
        }

        assertThat(keys).isNotEmpty().allMatch(key -> key.matches(
                "studyroom:availability:v1:\\{room:\\d+}:(generation|\\d+:\\d+)"), "a room's generation or interval");
        String stored = redis.opsForValue().get(AvailabilityCache.entryKey(main, ten, noon));
        DocumentContext json = JsonPath.parse(stored);
        Map<String, Object> entry = json.read("$");
        Map<String, Object> availability = json.read("$.availability");
        Map<String, Object> response = json.read("$.availability.response");
        Map<String, Object> seat = json.read("$.availability.response.availableSeats[0]");
        assertThat(entry).containsOnlyKeys("generation", "availability");
        assertThat(availability).containsOnlyKeys("response", "opensAt", "closesAt");
        assertThat(response).containsOnlyKeys("roomId", "roomCode", "roomName", "startTime", "endTime", "activeSeats",
                "availableSeats");
        assertThat(seat).containsOnlyKeys("id", "label", "hasPowerOutlet", "nearWindow");
        assertThat(stored).doesNotContain(booker.email(), "\"" + reservation + "\"", "user", "token");
    }

    // ---- Helpers ----

    private List<String> free(long roomId, Instant start, Instant end) {
        return api.availability(student, roomId, start, end).expect(200).read("$.availableSeats[*].label");
    }

    /** {@code GET /api/v1/rooms/{id}/availability} with the times exactly as given. */
    private Reply availability(TestUser user, long roomId, String start, String end) {
        return api.client().get("/api/v1/rooms/" + roomId + "/availability?startTime=" + BookingApi.encode(start)
                + "&endTime=" + BookingApi.encode(end), api.token(user));
    }

    /** An instant in ISO-8601 with an offset: the library's, or the one given. */
    private String format(Instant instant, String offset) {
        return offset.equals("library") ? fixture.iso(instant)
                : DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(instant.atOffset(ZoneOffset.of(offset)));
    }

    private long seat(String label) {
        return catalog.seat(MAIN, label);
    }

    private long version(String table, long id) {
        return jdbc.queryForObject("SELECT version FROM " + table + " WHERE id = ?", Long.class, id);
    }

    private String generation(long roomId) {
        return redis.opsForValue().get(AvailabilityCache.generationKey(roomId));
    }

    private double count(String name, String... tags) {
        Counter counter = meters.find(name).tags(tags).counter();
        return counter == null ? 0 : counter.count();
    }

    private long timed(String name) {
        Timer timer = meters.find(name).timer();
        return timer == null ? 0 : timer.count();
    }

    private double invalidations(String cause, String outcome) {
        return count(AvailabilityCache.INVALIDATIONS_METRIC, "cause", cause, "outcome", outcome);
    }

    private double allInvalidations() {
        return meters.find(AvailabilityCache.INVALIDATIONS_METRIC).counters().stream().mapToDouble(Counter::count).sum();
    }

    private Lookups lookups() {
        return new Lookups(count(AvailabilityCache.LOOKUPS_METRIC, "result", "hit"),
                count(AvailabilityCache.LOOKUPS_METRIC, "result", "miss"),
                count(AvailabilityCache.LOOKUPS_METRIC, "result", "coalesced"),
                count(AvailabilityCache.LOOKUPS_METRIC, "result", "fallback"));
    }

    /** The lookup counters at a moment, or the difference between two moments. */
    private record Lookups(double hits, double misses, double coalesced, double fallbacks) {

        Lookups minus(Lookups earlier) {
            return new Lookups(hits - earlier.hits, misses - earlier.misses, coalesced - earlier.coalesced,
                    fallbacks - earlier.fallbacks);
        }
    }
}

package com.studyroom.availability;

import com.studyroom.cache.RedisCircuitBreaker;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

/**
 * The Redis cache-aside layer over availability ({@link AvailabilityQuery}), when
 * {@code studyroom.cache.enabled} is true: a lookup answered from Redis is a hit; otherwise
 * PostgreSQL answers, and the answer is stored for {@code studyroom.cache.availability-ttl}. A
 * booking never asks it: PostgreSQL's exclusion constraints decide every booking.
 *
 * <h2>Keys</h2>
 *
 * <pre>
 * studyroom:availability:v1:{room:42}:generation             the room's current generation, 16 hex digits
 * studyroom:availability:v1:{room:42}:1795370400:1795377600  the answer for one interval, as JSON
 * </pre>
 *
 * <p>An interval is named by its start and end as epoch seconds (with nine digits of nanoseconds
 * after a dot, should an instant ever have any; on the slot grid it never does). So two requests for
 * the same instants share an answer whatever offsets they were written with
 * ({@code 10:00-08:00} and {@code 18:00Z} alike), and different intervals never do. The key holds
 * nothing but the room's id and the two instants: no user, no token, nothing a request could vary to
 * reach anything else, and it's at most about 100 characters. {@code v1} is the stored format's
 * version: a change to it (to {@link RoomAvailabilityResponse}, say) must come with {@code v2}, so
 * instances of different versions never read each other's entries. The braces are a hash tag: in a
 * Redis cluster, all of a room's keys share a slot, so one {@code MGET} reads two of them.
 *
 * <h2>Generations: invalidation without scanning</h2>
 *
 * <p>A room can have any number of cached intervals, and a change to the room must hide them all.
 * Each room has a <em>generation</em>, a random value, and every entry records the generation it was
 * computed in; a lookup reads the room's generation and the interval's entry in one {@code MGET}, and
 * an entry counts only if it belongs to the current generation. To invalidate a room, its generation is
 * replaced with a new random value: one {@code SET}, however many intervals are cached, and no
 * {@code KEYS} or {@code SCAN} ever. The old entries are never read again; they are overwritten, or
 * expire.
 *
 * <h2>The late write</h2>
 *
 * <p>A reader that misses queries PostgreSQL and then writes the answer. If a booking commits after
 * the query read the database, and its invalidation reaches Redis before the reader's write, a naive
 * cache would keep the reader's stale answer as if it were fresh. Here it can't: the reader reads the
 * generation <em>before</em> querying, and its entry carries that generation. A booking's
 * invalidation replaces the generation after its commit, so an answer computed before the commit
 * carries a generation that's no longer current by the time anyone could read it after the
 * invalidation, and it never counts. Conversely, a lookup that does find a current entry has the
 * answer of a query that started after every invalidation already applied. Generations are random, so
 * none ever comes back: not after an invalidation, and not after the generation key was evicted or
 * expired (then a reader starts a new one, with {@code SET ... NX GET}, and the room misses once).
 *
 * <p>What remains: a lookup that runs while a change is between its commit and its invalidation (a
 * millisecond, normally) can still see the earlier answer, as a database read that started a moment
 * earlier would.
 *
 * <h2>Concurrent misses</h2>
 *
 * <p>Concurrent misses of the same interval in the same generation share one query on this instance:
 * the first runs it, the others wait for its answer instead of each taking a database connection. A
 * room's change invalidates every interval at once, and a popular interval would otherwise send a
 * burst of identical queries to PostgreSQL after each one. Nothing is shared across instances (no
 * distributed lock): at most one query per instance. A failure of the first query isn't shared: each
 * waiting request then queries on its own, as without a cache.
 *
 * <h2>Redis unavailable</h2>
 *
 * <p>Never a failed request because of Redis. A lookup or a store that fails, times out
 * ({@code spring.data.redis.timeout}) or isn't attempted because the {@link RedisCircuitBreaker} is
 * open, is answered from PostgreSQL, and nothing is stored. An invalidation that fails (or isn't
 * attempted) is kept, one per room, and applied as soon as Redis answers again: before this instance
 * reads from Redis next, or with its next invalidation. Until then, the room's answers that were
 * cached before can be served stale, by other instances too, for at most the TTL; that bound is the
 * reason the TTL is short.
 *
 * <p>Metrics: {@value #LOOKUPS_METRIC} by {@code result} ({@code hit}, {@code miss}, {@code coalesced}
 * for a miss that waited for another's query, {@code fallback} for PostgreSQL without Redis);
 * {@value #INVALIDATIONS_METRIC} by {@code cause} and {@code outcome} ({@code done}, {@code deferred},
 * {@code retried}); the gauge {@value #DEFERRED_METRIC}, the rooms whose invalidation is still due;
 * and {@link RedisCircuitBreaker#ERRORS_METRIC}. No tag holds a room, a seat, a user or a time.
 */
final class AvailabilityCache {

    /** Lookups by {@code result}: {@code hit}, {@code miss}, {@code coalesced}, {@code fallback}. */
    static final String LOOKUPS_METRIC = "studyroom.cache.availability.lookups";
    /** Rooms invalidated, by {@code cause} and {@code outcome}: {@code done}, {@code deferred}, {@code retried}. */
    static final String INVALIDATIONS_METRIC = "studyroom.cache.availability.invalidations";
    /** Rooms whose invalidation failed and is still due. */
    static final String DEFERRED_METRIC = "studyroom.cache.availability.deferred";

    static final String KEY_PREFIX = "studyroom:availability:v1:";

    /**
     * How long a room's generation lives after it was last set: far longer than any entry, so it
     * expires only for a room nobody changed in a day. Then the next lookup starts a new one, and the
     * room's cached intervals miss once. Nothing in this cache lives without an expiry.
     */
    static final Duration GENERATION_TTL = Duration.ofDays(1);

    private static final Logger log = LoggerFactory.getLogger(AvailabilityCache.class);

    /**
     * The stored format, read strictly: an entry that doesn't match it exactly (written by another
     * version that forgot to change {@code v1}, or damaged) is a miss, and is replaced.
     * {@code AvailabilityCacheFormatTest} pins it.
     */
    static final JsonMapper JSON = JsonMapper.builder()
            .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .enable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
            .enable(DeserializationFeature.FAIL_ON_MISSING_CREATOR_PROPERTIES)
            .enable(DeserializationFeature.FAIL_ON_NULL_CREATOR_PROPERTIES)
            .build();

    private final StringRedisTemplate redis;
    private final RedisCircuitBreaker breaker;
    private final Duration ttl;
    private final MeterRegistry meters;
    private final SecureRandom random = new SecureRandom();

    /** The queries running on this instance, by entry key and generation: what concurrent misses wait for. */
    private final Map<String, CompletableFuture<Availability>> running = new ConcurrentHashMap<>();
    /** The rooms whose invalidation failed, each with the latest failure; replaced, never merged. */
    private final Map<Long, Deferral> deferred = new ConcurrentHashMap<>();

    AvailabilityCache(StringRedisTemplate redis, RedisCircuitBreaker breaker, Duration ttl, MeterRegistry meters) {
        this.redis = redis;
        this.breaker = breaker;
        this.ttl = ttl;
        this.meters = meters;
        Gauge.builder(DEFERRED_METRIC, deferred, Map::size)
                .description("Rooms whose availability cache invalidation failed and is still due")
                .register(meters);
    }

    // ---- Keys ----

    static String generationKey(long roomId) {
        return KEY_PREFIX + "{room:" + roomId + "}:generation";
    }

    static String entryKey(long roomId, Instant start, Instant end) {
        return KEY_PREFIX + "{room:" + roomId + "}:" + epochSeconds(start) + ":" + epochSeconds(end);
    }

    /** An instant, exactly: its epoch second, and its nanoseconds after a dot if it has any. */
    static String epochSeconds(Instant instant) {
        return instant.getNano() == 0 ? Long.toString(instant.getEpochSecond())
                : instant.getEpochSecond() + "." + "%09d".formatted(instant.getNano());
    }

    // ---- Reading ----

    /**
     * The room's availability for [{@code start}, {@code end}): from Redis if the room's current
     * generation has it, otherwise from {@code database}, which is then stored. Never fails because of
     * Redis: without it, {@code database} answers and nothing is stored. Whatever {@code database}
     * throws (an unknown or inactive room, an interval outside the room's hours) propagates as it is,
     * and nothing is cached.
     *
     * @param database the query for exactly this room and interval
     */
    Availability find(long roomId, Instant start, Instant end, Supplier<Availability> database) {
        Lookup lookup = lookUp(roomId, start, end);
        if (lookup == null) {
            count("fallback");
            return database.get();
        }
        if (lookup.found() != null) {
            count("hit");
            return lookup.found();
        }
        return load(lookup, database);
    }

    /** The room's generation and the interval's entry, if current; {@code null} if Redis can't be asked. */
    private Lookup lookUp(long roomId, Instant start, Instant end) {
        if (!breaker.allowsCalls()) {
            return null;
        }
        String generationKey = generationKey(roomId);
        String entryKey = entryKey(roomId, start, end);
        List<String> values;
        String generation;
        try {
            applyDeferred();
            values = redis.opsForValue().multiGet(List.of(generationKey, entryKey));
            generation = values.get(0);
            if (generation == null) {
                generation = startGeneration(generationKey);
            }
            breaker.recordSuccess();
        } catch (RuntimeException failure) {
            breaker.recordFailure("lookup", failure);
            return null;
        }
        // A new generation has no entries yet; an entry of an older one is stale.
        String stored = values.get(0) == null ? null : values.get(1);
        return new Lookup(entryKey, generation, decode(stored, generation, roomId, start, end));
    }

    /**
     * Starts the room's generation when it has none (the first lookup ever, or one after the key
     * expired): a new random value, unless another lookup set one first, which then wins.
     */
    private String startGeneration(String generationKey) {
        String fresh = newGeneration();
        String existing = redis.opsForValue().setGet(generationKey, fresh, set -> set.ifAbsent().expire(GENERATION_TTL));
        return existing != null ? existing : fresh;
    }

    /** The stored answer, if it belongs to this generation and to this room and interval; otherwise {@code null}. */
    private Availability decode(String stored, String generation, long roomId, Instant start, Instant end) {
        if (stored == null) {
            return null;
        }
        Entry entry;
        try {
            entry = JSON.readValue(stored, Entry.class);
        } catch (JacksonException unreadable) {
            meters.counter(RedisCircuitBreaker.ERRORS_METRIC, "operation", "decode").increment();
            log.warn("An availability cache entry of room {} couldn't be read ({}); it's treated as a miss and replaced",
                    roomId, unreadable.getClass().getSimpleName());
            return null;
        }
        if (!entry.generation().equals(generation)) {
            return null;
        }
        RoomAvailabilityResponse response = entry.availability().response();
        if (response.roomId() != roomId || !response.startTime().equals(start) || !response.endTime().equals(end)) {
            // Impossible unless keys collided; never serve another room's or interval's answer.
            meters.counter(RedisCircuitBreaker.ERRORS_METRIC, "operation", "decode").increment();
            log.warn("An availability cache entry of room {} held another room's or interval's answer; it's treated as a "
                    + "miss and replaced", roomId);
            return null;
        }
        return entry.availability();
    }

    /**
     * Queries PostgreSQL for a miss, sharing the query with concurrent misses of the same entry in the
     * same generation on this instance, and stores the answer.
     */
    private Availability load(Lookup lookup, Supplier<Availability> database) {
        String query = lookup.entryKey() + "@" + lookup.generation();
        CompletableFuture<Availability> mine = new CompletableFuture<>();
        CompletableFuture<Availability> first = running.putIfAbsent(query, mine);
        if (first != null) {
            count("coalesced");
            try {
                return first.join();
            } catch (CompletionException | CancellationException firstFailed) {
                // Not shared: this request asks PostgreSQL itself, and gets its own answer or error.
                return database.get();
            }
        }
        count("miss");
        try {
            Availability fresh = database.get();
            mine.complete(fresh);
            store(lookup, fresh);
            return fresh;
        } catch (RuntimeException | Error failure) {
            mine.completeExceptionally(failure);
            throw failure;
        } finally {
            running.remove(query, mine);
        }
    }

    private void store(Lookup lookup, Availability fresh) {
        String value;
        try {
            value = JSON.writeValueAsString(new Entry(lookup.generation(), fresh));
        } catch (JacksonException unwritable) {
            meters.counter(RedisCircuitBreaker.ERRORS_METRIC, "operation", "encode").increment();
            log.warn("An availability answer couldn't be written to the cache ({}); it's served uncached",
                    unwritable.getClass().getSimpleName());
            return;
        }
        if (!breaker.allowsCalls()) {
            return;
        }
        try {
            redis.opsForValue().set(lookup.entryKey(), value, ttl);
            breaker.recordSuccess();
        } catch (RuntimeException failure) {
            breaker.recordFailure("store", failure);
        }
    }

    // ---- Invalidation ----

    /**
     * Hides every cached answer for these rooms, whatever their intervals: a new generation for each,
     * one {@code SET} per room. Called once the change has committed. Never fails: a room Redis can't
     * be reached for is kept, and invalidated as soon as Redis answers again (before this instance
     * reads from it next, or with its next invalidation).
     *
     * @param cause what changed, one of a few fixed words: the metric's tag
     */
    void invalidate(Collection<Long> roomIds, String cause) {
        List<Long> remaining = new ArrayList<>(roomIds);
        if (!breaker.allowsCalls()) {
            defer(remaining, cause);
            return;
        }
        try {
            while (!remaining.isEmpty()) {
                renewGeneration(remaining.getFirst());
                remaining.removeFirst();
                count(cause, "done");
            }
            breaker.recordSuccess();
            applyDeferred();
        } catch (RuntimeException failure) {
            breaker.recordFailure("invalidation", failure);
            defer(remaining, cause);
        }
    }

    /** Whether rooms still wait for an invalidation that failed. For tests. */
    boolean hasDeferredInvalidations() {
        return !deferred.isEmpty();
    }

    private void defer(List<Long> roomIds, String cause) {
        for (Long roomId : roomIds) {
            deferred.put(roomId, new Deferral(cause));
            count(cause, "deferred");
        }
        if (!roomIds.isEmpty()) {
            log.debug("Availability cache: the invalidation of {} room(s) ({}) is deferred until Redis answers",
                    roomIds.size(), cause);
        }
    }

    /**
     * Applies the invalidations that failed, throwing on the first Redis failure and keeping the rest.
     * A room deferred again meanwhile keeps its newer deferral: the {@code SET} here might have come
     * before that change's commit.
     */
    private void applyDeferred() {
        if (deferred.isEmpty()) {
            return;
        }
        int applied = 0;
        for (Map.Entry<Long, Deferral> room : deferred.entrySet()) {
            Deferral deferral = room.getValue();
            renewGeneration(room.getKey());
            if (deferred.remove(room.getKey(), deferral)) {
                count(deferral.cause(), "retried");
                applied++;
            }
        }
        if (applied > 0) {
            log.info("Availability cache: {} deferred room invalidation(s) applied now that Redis answers", applied);
        }
    }

    private void renewGeneration(long roomId) {
        redis.opsForValue().set(generationKey(roomId), newGeneration(), GENERATION_TTL);
    }

    private String newGeneration() {
        return HexFormat.of().toHexDigits(random.nextLong());
    }

    private void count(String result) {
        meters.counter(LOOKUPS_METRIC, "result", result).increment();
    }

    private void count(String cause, String outcome) {
        meters.counter(INVALIDATIONS_METRIC, "cause", cause, "outcome", outcome).increment();
    }

    /** What a lookup found: where the answer goes, the generation it belongs to, and the answer, if current. */
    private record Lookup(String entryKey, String generation, Availability found) {
    }

    /** What's stored under an entry key: the generation the answer was computed in, and the answer. */
    record Entry(String generation, Availability availability) {
    }

    /**
     * One failed invalidation of a room. Compared by identity, on purpose: a newer failure for the same
     * room replaces it, and the retry then leaves the newer one in place.
     */
    private static final class Deferral {

        private final String cause;

        Deferral(String cause) {
            this.cause = cause;
        }

        String cause() {
            return cause;
        }
    }
}

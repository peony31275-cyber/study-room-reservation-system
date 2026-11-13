package com.studyroom.reservation;

import com.studyroom.common.error.ConnectionPoolExhaustion;
import com.studyroom.common.error.DatabaseErrorTranslator;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The lifecycle's automatic changes, which no request makes: a {@code CONFIRMED} reservation whose
 * check-in window has closed becomes {@code NO_SHOW}, and a {@code CHECKED_IN} reservation that has
 * ended becomes {@code COMPLETED}. {@link ReservationLifecycleScheduler} runs it every
 * {@code studyroom.lifecycle.interval}; the tests call {@link #run} with the instants they choose.
 *
 * <p><strong>A run settles everything due at its instant,</strong> however long ago it became due,
 * so the first run after downtime catches up at once: the no-shows first, then the completions, each
 * in batches of at most {@code studyroom.lifecycle.batch-size}. When each one is due is the booking
 * rules' to say ({@link BookingPolicy}): a no-show from the first instant after start plus
 * {@code check-in.closes-after}, a completion at the end. A batch is one statement in a short
 * transaction of its own:
 *
 * <pre>
 * WITH due AS MATERIALIZED (
 *     SELECT id FROM reservation
 *     WHERE status = 'CONFIRMED'
 *       AND tstzrange(start_time, end_time, '[)') &amp;&amp; tstzrange(NULL, :cutoff, '[)')  -- started before the cutoff
 *       AND NOT (id = ANY (:excluded))
 *     LIMIT :limit
 *     FOR UPDATE SKIP LOCKED)
 * UPDATE reservation AS r SET status = 'NO_SHOW', updated_at = :now, version = r.version + 1
 * FROM due WHERE r.id = due.id AND r.status = 'CONFIRMED'
 * RETURNING (SELECT seat.room_id FROM seat WHERE seat.id = r.seat_id) AS room_id
 * </pre>
 *
 * <ul>
 *   <li><strong>Nothing is loaded into memory,</strong> and no entity is involved: PostgreSQL
 *       selects, locks and changes the rows, and returns the room of each one it changed (a seat
 *       never changes rooms), so the batch's size is how many rows come back. Another batch follows
 *       while one comes back full. No connection is held between batches, nor between runs.</li>
 *   <li><strong>Each batch announces the rooms it touched,</strong> once, with
 *       {@link SeatOccupancyChanged}, inside its transaction: the availability cache invalidates
 *       them after that batch has committed, and a batch that rolls back announces nothing. The
 *       cache is never needed for a change: with Redis down, the batch commits all the same.</li>
 *   <li><strong>Never twice, never a wrong change.</strong> {@code FOR UPDATE SKIP LOCKED} locks a
 *       batch's rows and passes over every row another transaction holds: another instance's batch,
 *       a check-in or a cancellation in progress. It never waits, so instances share the work and
 *       can't deadlock. A row changed and committed after the statement began is read again in its
 *       latest version before it's locked (READ COMMITTED's re-check), so a reservation checked in a
 *       moment earlier is no longer {@code CONFIRMED}, and isn't taken. The {@code UPDATE} names the
 *       status once more, and the trigger {@code reservation_status_transition_allowed} would refuse
 *       anything else anyway.</li>
 *   <li><strong>Consistent with optimistic locking:</strong> each change increments {@code version}
 *       and sets {@code updated_at}, as a change through JPA does. A request that read the
 *       reservation before, such as a check-in at the window's last instant, matches no row with its
 *       {@code UPDATE ... WHERE version = ?} and gets 409 {@code OPTIMISTIC_LOCK_CONFLICT}.</li>
 *   <li><strong>Served by the exclusion constraints' partial GiST indexes,</strong> which hold
 *       active reservations only. The conditions are written for them, as the repository's queries
 *       are: {@code range && [-∞, cutoff)} is "starts before the cutoff", {@code range << [now, ∞)}
 *       is "ends at or before now". However long the history grows, a run reads active reservations
 *       only, and the job needs no index of its own ({@code ReservationQueryPlansIT}).</li>
 *   <li><strong>One refused row doesn't hold up the rest.</strong> A batch that fails is rolled back
 *       whole, and its rows are then changed one by one, each in a transaction of its own. A row the
 *       database refuses (say a rule a later migration adds, or a creation time ahead of this
 *       instance's clock) is logged with its id and SQLSTATE, counted as failed, left exactly as it
 *       was and passed over for the rest of the run. The next run tries it again.</li>
 * </ul>
 *
 * <p><strong>What it reports.</strong> One log line per run that recorded, skipped or failed
 * anything, with the counts, never a line per reservation (a run with nothing to do logs at debug
 * level only). "Skipped" are reservations still due when the run ended: another transaction held
 * them as the run passed, and whichever holds them, or the next run, settles them. The same counts go
 * to the Micrometer counter {@value #RESERVATIONS_METRIC} (tags {@code transition} and
 * {@code outcome}), and every run's duration to the timer {@value #RUNS_METRIC}.
 *
 * <p>No notifications and no penalties: a no-show is recorded, and that's all.
 */
@Component
class ReservationLifecycle {

    /** Reservations by {@code transition} ({@code no-show}, {@code completion}) and {@code outcome} ({@code processed}, {@code skipped}, {@code failed}). */
    static final String RESERVATIONS_METRIC = "studyroom.lifecycle.reservations";
    /** The duration of every run. */
    static final String RUNS_METRIC = "studyroom.lifecycle.runs";

    /** A bound no batch comes near (one statement on a few hundred rows), so a stuck one can't hold its connection forever. */
    private static final int TRANSACTION_TIMEOUT_SECONDS = 30;

    private static final Logger log = LoggerFactory.getLogger(ReservationLifecycle.class);

    private final NamedParameterJdbcTemplate jdbc;
    private final TransactionTemplate transaction;
    private final BookingPolicy policy;
    private final int batchSize;
    private final MeterRegistry meters;
    private final ApplicationEventPublisher events;
    private final DatabaseErrorTranslator databaseErrors = new DatabaseErrorTranslator();

    ReservationLifecycle(NamedParameterJdbcTemplate jdbc, PlatformTransactionManager transactionManager, BookingPolicy policy,
            LifecycleSettings settings, MeterRegistry meters, ApplicationEventPublisher events) {
        this.jdbc = jdbc;
        this.transaction = new TransactionTemplate(transactionManager);
        this.transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.transaction.setTimeout(TRANSACTION_TIMEOUT_SECONDS);
        this.policy = policy;
        this.batchSize = settings.batchSize();
        this.meters = meters;
        this.events = events;
    }

    /**
     * Records every no-show and completion due at {@code now}. A failure is logged and counted, never
     * thrown: the next run starts afresh.
     *
     * @param now the run's instant, normally the application clock's. Truncated to microseconds, the
     *            precision of {@code timestamptz}, which never makes a change early: it's the update
     *            time recorded, exactly.
     * @throws IllegalStateException if called inside a transaction: each batch must commit on its own
     */
    Outcome run(Instant now) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("The reservation lifecycle must run outside a transaction: each batch "
                    + "commits on its own");
        }
        Instant at = now.truncatedTo(ChronoUnit.MICROS);
        long started = System.nanoTime();
        Result noShows = settle(Transition.NO_SHOW, policy.noShowIfStartedBefore(at), at);
        Result completions = settle(Transition.COMPLETION, at, at);
        Outcome outcome = new Outcome(at, noShows, completions, Duration.ofNanos(System.nanoTime() - started));
        report(outcome);
        return outcome;
    }

    /** One transition's batches, until one comes back short; then how many are still due. */
    private Result settle(Transition transition, Instant cutoff, Instant now) {
        Set<Long> refused = new LinkedHashSet<>();
        int processed = 0;
        try {
            Batch batch;
            do {
                batch = settleBatch(transition, cutoff, now, refused);
                processed += batch.settled();
            } while (!batch.last());
            Integer stillDue = inTransaction(() -> jdbc.queryForObject(transition.countDue,
                    parameters(cutoff, now, refused), Integer.class));
            return new Result(processed, stillDue == null ? 0 : stillDue, refused.size(), true);
        } catch (RuntimeException failure) {
            if (ConnectionPoolExhaustion.causedBy(failure)) {
                log.warn("The reservation lifecycle got no database connection in time; {} {}s recorded, the rest are "
                        + "left for the next run", processed, transition.label);
            } else {
                log.error("The reservation lifecycle stopped recording {}s after {}; the rest are left for the next run",
                        transition.label, processed, failure);
            }
            return new Result(processed, 0, refused.size(), false);
        }
    }

    /**
     * One batch. If the database refuses it, the batch is rolled back whole, and the rows it would
     * have changed are changed one by one, each in a transaction of its own, so only a row the
     * database refuses stays behind.
     */
    private Batch settleBatch(Transition transition, Instant cutoff, Instant now, Set<Long> refused) {
        Map<String, Object> parameters = parameters(cutoff, now, refused);
        try {
            int settled = inTransaction(() -> change(transition, transition.settleBatch, parameters));
            return new Batch(settled, settled < batchSize);
        } catch (DataAccessException failure) {
            DatabaseErrorTranslator.Translation error = databaseErrors.translate(failure);
            log.debug("A batch of {}s failed (SQLSTATE {}, constraint {}); changing its reservations one by one",
                    transition.label, error.sqlState(), error.constraint());
            List<Long> candidates = inTransaction(() -> jdbc.queryForList(transition.candidates, parameters, Long.class));
            int settled = 0;
            int failed = 0;
            for (Long id : candidates) {
                try {
                    settled += inTransaction(() -> change(transition, transition.settleOne,
                            Map.of("id", id, "cutoff", utc(cutoff), "now", utc(now))));
                } catch (DataAccessException rowFailure) {
                    DatabaseErrorTranslator.Translation rowError = databaseErrors.translate(rowFailure);
                    // Ids and SQLSTATE only: the database's message can contain the row's values.
                    log.warn("The reservation lifecycle couldn't record reservation {} as {}: the database refused it "
                            + "(SQLSTATE {}, constraint {}). It stays {} and is tried again next run.", id,
                            transition.to, rowError.sqlState(), rowError.constraint(), transition.from);
                    refused.add(id);
                    failed++;
                }
            }
            // A short list means there's nothing more; a pass that changed and refused nothing (every row
            // held by another transaction) leaves the rest to the next run rather than going round again.
            boolean last = candidates.size() < batchSize || settled + failed == 0;
            return new Batch(settled, last);
        }
    }

    /**
     * Runs one of the transition's changing statements, in the caller's transaction, and announces the
     * rooms it touched: acted on once that transaction has committed, never if it rolls back.
     *
     * @return how many reservations it changed: one row comes back for each, with its room
     */
    private int change(Transition transition, String sql, Map<String, Object> parameters) {
        List<Long> rooms = jdbc.queryForList(sql, parameters, Long.class);
        if (!rooms.isEmpty()) {
            events.publishEvent(new SeatOccupancyChanged(Set.copyOf(rooms), transition.announced));
        }
        return rooms.size();
    }

    private <T> T inTransaction(Supplier<T> work) {
        return transaction.execute(status -> work.get());
    }

    /** The excluded ids go as one {@code bigint[]} parameter, never NULL: {@code id = ANY ('{}')} is false. */
    private Map<String, Object> parameters(Instant cutoff, Instant now, Set<Long> refused) {
        return Map.of("cutoff", utc(cutoff), "now", utc(now), "excluded", refused.toArray(Long[]::new), "limit", batchSize);
    }

    private static OffsetDateTime utc(Instant instant) {
        return instant.atOffset(ZoneOffset.UTC);
    }

    private void report(Outcome outcome) {
        for (var entry : Map.of(Transition.NO_SHOW, outcome.noShows(), Transition.COMPLETION, outcome.completions())
                .entrySet()) {
            Result result = entry.getValue();
            count(entry.getKey(), "processed", result.processed());
            count(entry.getKey(), "skipped", result.skipped());
            count(entry.getKey(), "failed", result.failed());
        }
        meters.timer(RUNS_METRIC).record(outcome.duration().toNanos(), TimeUnit.NANOSECONDS);
        if (outcome.isQuiet()) {
            log.debug("Reservation lifecycle at {}: nothing was due ({} ms)", outcome.at(), outcome.duration().toMillis());
            return;
        }
        log.info("Reservation lifecycle at {}: no-shows recorded {}, completions recorded {}, skipped {} (held by another "
                + "transaction), failed {}, in {} ms{}", outcome.at(), outcome.noShows().processed(),
                outcome.completions().processed(), outcome.noShows().skipped() + outcome.completions().skipped(),
                outcome.noShows().failed() + outcome.completions().failed(), outcome.duration().toMillis(),
                outcome.isComplete() ? "" : "; stopped early, see the error above");
    }

    private void count(Transition transition, String outcome, int amount) {
        if (amount > 0) {
            meters.counter(RESERVATIONS_METRIC, "transition", transition.label, "outcome", outcome).increment(amount);
        }
    }

    /**
     * The two automatic changes, with their SQL. The statuses are literals, so that PostgreSQL can
     * prove each statement's rows lie in the exclusion constraints' partial indexes
     * ({@code WHERE status IN ('CONFIRMED', 'CHECKED_IN')}); the range conditions repeat the
     * constraints' expression exactly, as the repository's queries do.
     */
    enum Transition {

        /** {@code CONFIRMED} to {@code NO_SHOW}: started before the cutoff, now minus {@code check-in.closes-after}. */
        NO_SHOW("no-show", ReservationStatus.CONFIRMED, ReservationStatus.NO_SHOW, SeatOccupancyChanged.Cause.NO_SHOW,
                "tstzrange(start_time, end_time, '[)') && tstzrange(NULL, :cutoff, '[)')"),

        /** {@code CHECKED_IN} to {@code COMPLETED}: ended at or before the cutoff, now. */
        COMPLETION("completion", ReservationStatus.CHECKED_IN, ReservationStatus.COMPLETED,
                SeatOccupancyChanged.Cause.COMPLETION,
                "tstzrange(start_time, end_time, '[)') << tstzrange(:cutoff, NULL, '[)')");

        final String label;
        final ReservationStatus from;
        final ReservationStatus to;
        /** What a batch of this transition announces for the rooms it touched. */
        final SeatOccupancyChanged.Cause announced;
        /**
         * Changes up to {@code :limit} due rows other than {@code :excluded}, skipping locked ones; one
         * row back per change, with the reservation's room.
         */
        final String settleBatch;
        /** Changes the row {@code :id} if it's due and not locked; one row back, with its room, if it did. */
        final String settleOne;
        /** The ids of up to {@code :limit} due rows other than {@code :excluded}, without locking them. */
        final String candidates;
        /** How many rows other than {@code :excluded} are due. */
        final String countDue;

        Transition(String label, ReservationStatus from, ReservationStatus to, SeatOccupancyChanged.Cause announced,
                String rangeCondition) {
            this.label = label;
            this.from = from;
            this.to = to;
            this.announced = announced;
            String due = "status = '" + from.name() + "'\n  AND " + rangeCondition;
            String change = """
                    UPDATE reservation AS r
                    SET status = '%s', updated_at = :now, version = r.version + 1
                    FROM due
                    WHERE r.id = due.id AND r.status = '%s'
                    RETURNING (SELECT seat.room_id FROM seat WHERE seat.id = r.seat_id) AS room_id
                    """.formatted(to.name(), from.name());
            this.settleBatch = """
                    WITH due AS MATERIALIZED (
                        SELECT id FROM reservation
                        WHERE %s
                          AND NOT (id = ANY (:excluded))
                        LIMIT :limit
                        FOR UPDATE SKIP LOCKED)
                    """.formatted(due.replace("\n", "\n        ")) + change;
            this.settleOne = """
                    WITH due AS MATERIALIZED (
                        SELECT id FROM reservation
                        WHERE id = :id
                          AND %s
                        FOR UPDATE SKIP LOCKED)
                    """.formatted(due.replace("\n", "\n        ")) + change;
            this.candidates = """
                    SELECT id FROM reservation
                    WHERE %s
                      AND NOT (id = ANY (:excluded))
                    LIMIT :limit
                    """.formatted(due.replace("\n", "\n    "));
            this.countDue = """
                    SELECT count(*) FROM reservation
                    WHERE %s
                      AND NOT (id = ANY (:excluded))
                    """.formatted(due.replace("\n", "\n    "));
        }
    }

    /** A batch: how many it changed, and whether it was the last of its transition's run. */
    private record Batch(int settled, boolean last) {
    }

    /**
     * One transition's part of a run.
     *
     * @param processed reservations it changed
     * @param skipped   reservations still due when it finished: held by another transaction as the
     *                  run passed, and not refused
     * @param failed    reservations the database refused to change, left as they were
     * @param complete  {@code false} if it stopped early on an unexpected failure (logged); the counts
     *                  are then what it did before
     */
    record Result(int processed, int skipped, int failed, boolean complete) {
    }

    /** What a run did, at its instant. */
    record Outcome(Instant at, Result noShows, Result completions, Duration duration) {

        boolean isComplete() {
            return noShows.complete() && completions.complete();
        }

        /** Nothing recorded, skipped or failed, and nothing went wrong. */
        boolean isQuiet() {
            return isComplete() && noShows.processed() + noShows.skipped() + noShows.failed() + completions.processed()
                    + completions.skipped() + completions.failed() == 0;
        }
    }
}

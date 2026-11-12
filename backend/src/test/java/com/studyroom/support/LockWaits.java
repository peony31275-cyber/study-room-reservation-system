package com.studyroom.support;

import java.time.Duration;
import java.time.Instant;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Waits, through {@code pg_stat_activity}, until sessions are blocked on a lock while running a
 * given statement: how a staged race knows that the request under test has reached the lock it's
 * meant to wait on, without guessing with a sleep. Each check is a short query; between checks it
 * pauses 20 ms, and it gives up after 15 seconds.
 */
public final class LockWaits {

    private static final Duration LIMIT = Duration.ofSeconds(15);

    private LockWaits() {
    }

    /**
     * Returns once at least {@code count} sessions of this database wait for a lock while running a
     * statement whose text starts with {@code statementStart}, ignoring case.
     *
     * @throws AssertionError if that doesn't happen within 15 seconds
     */
    public static void awaitBlocked(JdbcTemplate jdbc, int count, String statementStart) {
        Instant deadline = Instant.now().plus(LIMIT);
        while (Instant.now().isBefore(deadline)) {
            Integer waiting = jdbc.queryForObject("""
                    SELECT count(*) FROM pg_stat_activity
                    WHERE datname = current_database() AND wait_event_type = 'Lock' AND query ILIKE ? || '%'
                    """, Integer.class, statementStart);
            if (waiting != null && waiting >= count) {
                return;
            }
            try {
                Thread.sleep(20);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(interrupted);
            }
        }
        throw new AssertionError("Fewer than " + count + " sessions ever waited on a lock in: " + statementStart);
    }
}

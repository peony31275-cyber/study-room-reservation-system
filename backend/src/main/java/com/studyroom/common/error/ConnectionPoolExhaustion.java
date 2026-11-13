package com.studyroom.common.error;

import java.sql.SQLTransientConnectionException;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;

/**
 * Recognizes a request that failed because the connection pool was exhausted: every connection was
 * in use, and none was returned within {@code spring.datasource.hikari.connection-timeout}. That's
 * a temporary shortage of a resource, answered with 503 {@link ErrorCode#SERVER_BUSY}: the request
 * wasn't carried out, and the client may send it again.
 *
 * <p>It has to be told apart from two other failures that look alike from a distance:
 *
 * <ul>
 *   <li><strong>The database can't be reached.</strong> HikariCP reports both with the same
 *       exception, an {@link SQLTransientConnectionException} once its wait times out. When the
 *       database is down, the pool has tried to open connections and failed, and it attaches its
 *       last failure, the driver's {@code PSQLException} (SQLSTATE {@code 08001} for a refused
 *       connection, for example), as both the cause and the next exception. When the pool is merely
 *       exhausted, there was no failure to attach: no cause, no next exception, no SQLSTATE. An
 *       outage stays a 500: the server is broken, and waiting a second won't mend it.</li>
 *   <li><strong>A business conflict</strong>, such as a seat already taken, is a 409 decided by the
 *       database. An exhausted pool decides nothing, so it must never become a 409.</li>
 * </ul>
 *
 * <p>Only the exception's type and structure are read, never its message, which names the pool and
 * its counts. Only HikariCP creates this exception type in this application: neither PostgreSQL's
 * driver, nor Hibernate, nor Spring do; they only wrap it ({@code ConnectionPoolExhaustionTest}
 * checks both shapes against a real pool).
 *
 * <p>A database that hangs instead of refusing connections can't be told from an exhausted pool
 * until the driver's own connect timeout fails (10 seconds by default): until then, nothing has
 * failed yet, and requests get the 503.
 */
public final class ConnectionPoolExhaustion {

    private ConnectionPoolExhaustion() {
    }

    /**
     * Whether {@code failure} was caused by the connection pool timing out while every connection was
     * in use, wherever the pool's exception sits in the cause chain: Spring wraps it in a
     * {@code CannotCreateTransactionException} or a {@code CannotGetJdbcConnectionException},
     * Hibernate in a {@code JDBCConnectionException}, Spring Security in an
     * {@code InternalAuthenticationServiceException}.
     */
    public static boolean causedBy(Throwable failure) {
        Set<Throwable> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Throwable current = failure; current != null && visited.add(current); current = current.getCause()) {
            if (current instanceof SQLTransientConnectionException timeout) {
                return timeout.getCause() == null && timeout.getNextException() == null;
            }
        }
        return false;
    }
}

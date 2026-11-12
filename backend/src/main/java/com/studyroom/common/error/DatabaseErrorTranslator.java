package com.studyroom.common.error;

import java.sql.SQLException;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.postgresql.util.PSQLException;
import org.postgresql.util.ServerErrorMessage;

/**
 * Translates PostgreSQL integrity errors into API errors.
 *
 * <p>It reads the SQLSTATE and the violated constraint's name from the driver's structured error
 * fields, wherever the {@link PSQLException} sits in the cause chain: Spring, Hibernate and JDBC
 * all wrap it differently. It never parses the human-readable message. That message varies with
 * PostgreSQL versions and server locales, and it can contain the offending values.
 *
 * <ol>
 *   <li>A constraint listed in {@link #KNOWN_CONSTRAINTS} gets its own code and message.</li>
 *   <li>Any other unique, foreign-key, restrict or exclusion violation means the request conflicts
 *       with existing data: {@link ErrorCode#RESOURCE_CONFLICT} (409).</li>
 *   <li>Any other integrity error (check, not-null, invalid value) means invalid data reached the
 *       database: {@link ErrorCode#DATA_INTEGRITY_VIOLATION} (400).</li>
 * </ol>
 *
 * <p>The returned detail is always a fixed, safe sentence. Constraint names, SQL and values never
 * reach the client.
 */
public final class DatabaseErrorTranslator {

    static final String UNIQUE_VIOLATION = "23505";
    static final String FOREIGN_KEY_VIOLATION = "23503";
    static final String RESTRICT_VIOLATION = "23001";
    static final String EXCLUSION_VIOLATION = "23P01";

    static final String CONFLICT_DETAIL = "The request conflicts with existing data.";
    static final String INVALID_DATA_DETAIL = "The request contains data that violates a data integrity rule.";

    /**
     * Constraints with a specific API error, matched on constraint name and SQLSTATE. The names
     * come from the Flyway migrations. To give another constraint its own error, add an entry
     * here.
     *
     * <p>The reservation exclusion constraints (V3) decide every booking conflict. When one
     * reservation breaks both, the same student reserving the same seat twice, PostgreSQL checks the
     * seat's constraint first, so the answer is {@link ErrorCode#SEAT_ALREADY_RESERVED}. A deadlock
     * (SQLSTATE 40P01) isn't an integrity error and never reaches this class: the booking workflow
     * locks first so that bookings queue instead of deadlocking, retries a transaction that was
     * aborted anyway, and answers 503 when the retries run out (docs/architecture.md, section 7.4).
     */
    private static final List<KnownConstraint> KNOWN_CONSTRAINTS = List.of(
            new KnownConstraint("app_user_email_unique", UNIQUE_VIOLATION,
                    ErrorCode.DUPLICATE_EMAIL, "An account with this email address already exists."),
            new KnownConstraint("room_code_unique", UNIQUE_VIOLATION,
                    ErrorCode.DUPLICATE_ROOM_CODE, "A room with this code already exists."),
            new KnownConstraint("seat_room_label_unique", UNIQUE_VIOLATION,
                    ErrorCode.DUPLICATE_SEAT_LABEL, "This room already has a seat with this label."),
            new KnownConstraint("reservation_seat_no_overlap", EXCLUSION_VIOLATION,
                    ErrorCode.SEAT_ALREADY_RESERVED, "The seat is already reserved for an overlapping time."),
            new KnownConstraint("reservation_user_no_overlap", EXCLUSION_VIOLATION,
                    ErrorCode.OVERLAPPING_RESERVATION, "You already have a reservation for an overlapping time."));

    /** SQLSTATEs meaning "conflicts with existing data", as opposed to "the data itself is invalid". */
    private static final Set<String> CONFLICT_STATES =
            Set.of(UNIQUE_VIOLATION, FOREIGN_KEY_VIOLATION, RESTRICT_VIOLATION, EXCLUSION_VIOLATION);

    /** Translates an integrity error raised while writing to the database. */
    public Translation translate(Throwable exception) {
        Optional<PSQLException> postgresError = findPostgresError(exception);
        String sqlState = postgresError.map(PSQLException::getSQLState).orElse(null);
        String constraint = postgresError
                .map(PSQLException::getServerErrorMessage)
                .map(ServerErrorMessage::getConstraint)
                .orElse(null);

        for (KnownConstraint known : KNOWN_CONSTRAINTS) {
            if (known.name().equals(constraint) && known.sqlState().equals(sqlState)) {
                return new Translation(known.code(), known.detail(), sqlState, constraint, true);
            }
        }
        if (sqlState != null && CONFLICT_STATES.contains(sqlState)) {
            return new Translation(ErrorCode.RESOURCE_CONFLICT, CONFLICT_DETAIL, sqlState, constraint, false);
        }
        return new Translation(ErrorCode.DATA_INTEGRITY_VIOLATION, INVALID_DATA_DETAIL, sqlState, constraint, false);
    }

    /**
     * The SQLSTATE of the PostgreSQL error behind {@code exception}, wherever it sits in the cause
     * chain; empty if there's none. Read from the driver's structured error, never from a message.
     */
    public static Optional<String> sqlStateOf(Throwable exception) {
        return findPostgresError(exception).map(PSQLException::getSQLState);
    }

    /** Finds the PostgreSQL error anywhere in the cause chain, including chained SQL exceptions. */
    static Optional<PSQLException> findPostgresError(Throwable exception) {
        Set<Throwable> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Throwable current = exception; current != null && visited.add(current); current = current.getCause()) {
            if (current instanceof PSQLException postgresError) {
                return Optional.of(postgresError);
            }
            if (current instanceof SQLException sqlException
                    && sqlException.getNextException() instanceof PSQLException next) {
                return Optional.of(next);
            }
        }
        return Optional.empty();
    }

    /**
     * The result of a translation: the API error to return, and, for server-side logging only, the
     * database's SQLSTATE and constraint name ({@code null} when unknown).
     *
     * @param recognized whether the constraint has a specific mapping, rather than a generic one
     */
    public record Translation(ErrorCode code, String detail, String sqlState, String constraint, boolean recognized) {
    }

    private record KnownConstraint(String name, String sqlState, ErrorCode code, String detail) {
    }
}

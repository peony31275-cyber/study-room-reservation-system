package com.studyroom.support;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.postgresql.util.PSQLException;
import org.postgresql.util.ServerErrorMessage;
import org.springframework.dao.DataAccessException;

/**
 * The PostgreSQL error behind an exception: its SQLSTATE and, where PostgreSQL reports them, the
 * violated constraint and column. It lets tests assert exactly which database rule fired.
 */
public record PostgresError(String sqlState, String constraint, String column) {

    /** Raised by triggers that guard an integrity rule no declarative constraint can express. */
    public static final String INTEGRITY_CONSTRAINT_VIOLATION = "23000";
    /** Deleting a row that an {@code ON DELETE RESTRICT} foreign key still refers to. */
    public static final String RESTRICT_VIOLATION = "23001";
    public static final String NOT_NULL_VIOLATION = "23502";
    public static final String FOREIGN_KEY_VIOLATION = "23503";
    public static final String UNIQUE_VIOLATION = "23505";
    public static final String CHECK_VIOLATION = "23514";
    /** A row conflicts with another under an exclusion constraint, such as overlapping reservations. */
    public static final String EXCLUSION_VIOLATION = "23P01";
    /**
     * PostgreSQL's deadlock detector aborted the transaction. Two transactions inserting conflicting
     * rows at the same moment can each wait for the other's row; one of them gets this instead of
     * {@link #EXCLUSION_VIOLATION}.
     */
    public static final String DEADLOCK_DETECTED = "40P01";
    public static final String INSUFFICIENT_PRIVILEGE = "42501";

    /** Finds the PostgreSQL error in the cause chain of {@code exception}. */
    public static PostgresError of(Throwable exception) {
        for (Throwable cause = exception; cause != null; cause = cause.getCause()) {
            if (cause instanceof PSQLException psqlException) {
                ServerErrorMessage message = psqlException.getServerErrorMessage();
                return new PostgresError(
                        psqlException.getSQLState(),
                        message == null ? null : message.getConstraint(),
                        message == null ? null : message.getColumn());
            }
        }
        throw new AssertionError("Expected a PostgreSQL error in the cause chain of: " + exception, exception);
    }

    /**
     * Runs {@code statement}, asserts that PostgreSQL rejected it with {@code expectedSqlState},
     * and returns the error for further assertions (for example on the constraint name).
     */
    public static PostgresError assertRejected(ThrowingCallable statement, String expectedSqlState) {
        Throwable thrown = catchThrowable(statement);
        assertThat(thrown)
                .as("expected PostgreSQL to reject the statement")
                .isInstanceOf(DataAccessException.class);
        PostgresError error = of(thrown);
        assertThat(error.sqlState()).as("SQLSTATE of: %s", thrown.getMessage()).isEqualTo(expectedSqlState);
        return error;
    }
}

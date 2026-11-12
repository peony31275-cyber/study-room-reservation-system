package com.studyroom.common.error;

import static org.assertj.core.api.Assertions.assertThat;

import com.studyroom.common.error.DatabaseErrorTranslator.Translation;
import java.sql.BatchUpdateException;
import org.hibernate.exception.ConstraintViolationException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.postgresql.util.PSQLException;
import org.postgresql.util.ServerErrorMessage;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;

/**
 * The translation rules, applied to genuine driver exceptions ({@link PSQLException} built from the
 * PostgreSQL wire format) wrapped the way JPA, JDBC and batch inserts wrap them.
 * {@code DatabaseErrorHandlingIT} repeats the important cases against a real database.
 */
class DatabaseErrorTranslatorTest {

    private final DatabaseErrorTranslator translator = new DatabaseErrorTranslator();

    @ParameterizedTest
    @CsvSource({
            "app_user_email_unique,  DUPLICATE_EMAIL",
            "room_code_unique,       DUPLICATE_ROOM_CODE",
            "seat_room_label_unique, DUPLICATE_SEAT_LABEL"})
    void knownUniqueConstraintsGetTheirOwnConflictCode(String constraint, ErrorCode expected) {
        Translation translation = translator.translate(thrownByJpa(postgresError("23505", constraint)));

        assertThat(translation.code()).isEqualTo(expected);
        assertThat(translation.code().status()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(translation.recognized()).isTrue();
        assertThat(translation.constraint()).isEqualTo(constraint);
    }

    /**
     * The two exclusion constraints that make double booking impossible (V3). Their SQLSTATE is
     * 23P01, exclusion_violation, and the constraint name alone tells the two conflicts apart.
     */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "reservation_seat_no_overlap | SEAT_ALREADY_RESERVED   | The seat is already reserved for an overlapping time.",
            "reservation_user_no_overlap | OVERLAPPING_RESERVATION | You already have a reservation for an overlapping time."})
    void theReservationExclusionConstraintsGetTheirOwnConflictCodes(String constraint, ErrorCode expected, String detail) {
        Translation translation = translator.translate(thrownByJpa(exclusionError(constraint)));

        assertThat(translation.code()).isEqualTo(expected);
        assertThat(translation.code().status()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(translation.detail()).isEqualTo(detail);
        assertThat(translation.recognized()).isTrue();
        assertThat(translation.sqlState()).isEqualTo("23P01");
        assertThat(translation.constraint()).isEqualTo(constraint);
    }

    @ParameterizedTest
    @CsvSource({
            "reservation_seat_no_overlap, SEAT_ALREADY_RESERVED",
            "reservation_user_no_overlap, OVERLAPPING_RESERVATION"})
    void theReservationConflictsAreRecognizedHoweverTheErrorIsWrapped(String constraint, ErrorCode expected) {
        PSQLException overlap = exclusionError(constraint);
        BatchUpdateException batch = new BatchUpdateException("Batch entry 0 was aborted", new int[0]);
        batch.setNextException(overlap);

        assertThat(translator.translate(thrownByJdbcTemplate(overlap)).code()).isEqualTo(expected);
        assertThat(translator.translate(new DataIntegrityViolationException("batch failed", batch)).code())
                .isEqualTo(expected);
    }

    @ParameterizedTest
    @CsvSource({"23505", "23503", "23514", "23000"})
    void aReservationConstraintNameOnlyCountsAsAnExclusionViolation(String sqlState) {
        Translation translation = translator.translate(thrownByJpa(postgresError(sqlState, "reservation_seat_no_overlap")));

        assertThat(translation.recognized()).isFalse();
        assertThat(translation.code()).isNotIn(ErrorCode.SEAT_ALREADY_RESERVED, ErrorCode.OVERLAPPING_RESERVATION);
    }

    @ParameterizedTest
    @CsvSource({
            "23505, room_amenity_pkey",
            "23503, seat_room_fk",
            "23001, seat_room_fk",
            "23503, reservation_seat_fk",
            "23001, reservation_user_fk",
            "23001, reservation_cancelled_by_fk",
            "23P01, some_future_exclusion_constraint"})
    void otherUniqueForeignKeyRestrictAndExclusionViolationsAreGenericConflicts(String sqlState, String constraint) {
        Translation translation = translator.translate(thrownByJpa(postgresError(sqlState, constraint)));

        assertThat(translation.code()).isEqualTo(ErrorCode.RESOURCE_CONFLICT);
        assertThat(translation.detail()).isEqualTo(DatabaseErrorTranslator.CONFLICT_DETAIL);
        assertThat(translation.recognized()).isFalse();
    }

    @ParameterizedTest
    @CsvSource({
            "23514, room_hours_valid",
            "23502,",
            "23000, seat_room_id_immutable",
            "22001,",
            "23514, reservation_end_after_start",
            "23514, reservation_status_valid",
            "23000, reservation_status_transition_allowed",
            "23000, reservation_user_and_seat_immutable"})
    void otherIntegrityErrorsMeanInvalidDataNotAConflict(String sqlState, String constraint) {
        Translation translation = translator.translate(thrownByJdbcTemplate(postgresError(sqlState, constraint)));

        assertThat(translation.code()).isEqualTo(ErrorCode.DATA_INTEGRITY_VIOLATION);
        assertThat(translation.code().status()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(translation.detail()).isEqualTo(DatabaseErrorTranslator.INVALID_DATA_DETAIL);
        assertThat(translation.recognized()).isFalse();
    }

    @Test
    void aKnownConstraintNameOnlyCountsWithTheExpectedSqlState() {
        Translation translation = translator.translate(thrownByJpa(postgresError("23514", "app_user_email_unique")));

        assertThat(translation.code()).isEqualTo(ErrorCode.DATA_INTEGRITY_VIOLATION);
        assertThat(translation.recognized()).isFalse();
    }

    @Test
    void findsThePostgresErrorHoweverItIsWrapped() {
        PSQLException duplicate = postgresError("23505", "room_code_unique");
        BatchUpdateException batch = new BatchUpdateException("Batch entry 0 was aborted", new int[0]);
        batch.setNextException(duplicate);

        assertThat(translator.translate(thrownByJpa(duplicate)).code()).isEqualTo(ErrorCode.DUPLICATE_ROOM_CODE);
        assertThat(translator.translate(thrownByJdbcTemplate(duplicate)).code()).isEqualTo(ErrorCode.DUPLICATE_ROOM_CODE);
        assertThat(translator.translate(new DataIntegrityViolationException("batch failed", batch)).code())
                .isEqualTo(ErrorCode.DUPLICATE_ROOM_CODE);
    }

    @Test
    void withoutAPostgresErrorTheResultIsAGenericIntegrityViolation() {
        Translation translation = translator.translate(
                new DataIntegrityViolationException("not-null property references a null or transient value"));

        assertThat(translation.code()).isEqualTo(ErrorCode.DATA_INTEGRITY_VIOLATION);
        assertThat(translation.sqlState()).isNull();
        assertThat(translation.constraint()).isNull();
    }

    @Test
    void theDetailNeverContainsTheDatabaseMessage() {
        Translation translation = translator.translate(thrownByJpa(postgresError("23505", "app_user_email_unique")));

        assertThat(translation.detail())
                .doesNotContain("alice@example.com")
                .doesNotContain("duplicate key")
                .doesNotContain("app_user_email_unique")
                .doesNotContain("insert");
    }

    @ParameterizedTest
    @CsvSource({"reservation_seat_no_overlap", "reservation_user_no_overlap"})
    void theDetailOfAReservationConflictNeverContainsTheDatabaseMessage(String constraint) {
        Translation translation = translator.translate(thrownByJpa(exclusionError(constraint)));

        assertThat(translation.detail())
                .doesNotContain(constraint)
                .doesNotContain("conflicting key")
                .doesNotContain("exclusion")
                .doesNotContain("tstzrange")
                .doesNotContain("Key (")
                .doesNotContain("2026-11-20")
                .doesNotContain("4711");
    }

    @Test
    void survivesACyclicCauseChain() {
        RuntimeException first = new RuntimeException("first");
        RuntimeException second = new RuntimeException("second", first);
        first.initCause(second);

        assertThat(translator.translate(new DataIntegrityViolationException("cyclic", first)).code())
                .isEqualTo(ErrorCode.DATA_INTEGRITY_VIOLATION);
    }

    /** A driver exception as PostgreSQL reports it: severity, SQLSTATE, message, detail and constraint name. */
    private static PSQLException postgresError(String sqlState, String constraint) {
        StringBuilder fields = new StringBuilder()
                .append("SERROR\0")
                .append("VERROR\0")
                .append('C').append(sqlState).append('\0')
                .append("Mduplicate key value violates unique constraint \"").append(constraint).append("\"\0")
                .append("DKey (email)=(alice@example.com) already exists.\0");
        if (constraint != null) {
            fields.append('n').append(constraint).append('\0');
        }
        return new PSQLException(new ServerErrorMessage(fields.toString()));
    }

    /**
     * An exclusion violation as PostgreSQL 18 reports it: the message names the constraint, and the
     * detail quotes both conflicting keys, ids and time ranges included.
     */
    private static PSQLException exclusionError(String constraint) {
        String fields = "SERROR\0"
                + "VERROR\0"
                + "C23P01\0"
                + "Mconflicting key value violates exclusion constraint \"" + constraint + "\"\0"
                + "DKey (seat_id, tstzrange(start_time, end_time, '[)'::text))=(4711, [\"2026-11-20 10:30:00+00\",\"2026-11-20 11:30:00+00\")) "
                + "conflicts with existing key (seat_id, tstzrange(start_time, end_time, '[)'::text))=(4711, [\"2026-11-20 10:00:00+00\",\"2026-11-20 11:00:00+00\")).\0"
                + "sreservation\0"
                + "treservation\0"
                + "n" + constraint + "\0";
        return new PSQLException(new ServerErrorMessage(fields));
    }

    /** What a Spring Data JPA repository throws: Spring's exception, wrapping Hibernate's, wrapping the driver's. */
    private static DataIntegrityViolationException thrownByJpa(PSQLException driverError) {
        ConstraintViolationException hibernate = new ConstraintViolationException(
                "could not execute statement", driverError, "insert into app_user (email) values (?)", null);
        return new DataIntegrityViolationException("could not execute statement [insert into app_user ...]", hibernate);
    }

    /** What JdbcTemplate throws: Spring's exception directly wrapping the driver's. */
    private static DataIntegrityViolationException thrownByJdbcTemplate(PSQLException driverError) {
        return new DataIntegrityViolationException("PreparedStatementCallback; SQL [insert into room ...]", driverError);
    }
}

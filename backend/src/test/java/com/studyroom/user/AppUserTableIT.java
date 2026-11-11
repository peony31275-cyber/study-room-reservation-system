package com.studyroom.user;

import static com.studyroom.support.PostgresError.CHECK_VIOLATION;
import static com.studyroom.support.PostgresError.NOT_NULL_VIOLATION;
import static com.studyroom.support.PostgresError.UNIQUE_VIOLATION;
import static com.studyroom.support.PostgresError.assertRejected;
import static org.assertj.core.api.Assertions.assertThat;

import com.studyroom.support.PostgresJpaTest;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * The {@code app_user} table as Flyway creates it, exercised with plain SQL.
 *
 * <p>These tests bypass JPA and the Java normalization entirely, so they prove the rules hold in
 * the database itself, even for code or tools that write to the table directly.
 */
@PostgresJpaTest
class AppUserTableIT {

    @Autowired
    private DataSource dataSource;

    private JdbcTemplate jdbc;

    @BeforeEach
    void createJdbcTemplate() {
        jdbc = new JdbcTemplate(dataSource);
    }

    // ---- Schema created by Flyway ----

    @Test
    void hasTheExpectedColumns() {
        List<String> columns = jdbc.query("""
                SELECT column_name, data_type, character_maximum_length, is_nullable,
                       column_default, is_identity, identity_generation
                FROM information_schema.columns
                WHERE table_schema = current_schema() AND table_name = 'app_user'
                ORDER BY ordinal_position
                """,
                (row, rowNumber) -> String.join(" | ",
                        row.getString("column_name"),
                        row.getString("data_type"),
                        String.valueOf(row.getObject("character_maximum_length")),
                        "nullable=" + row.getString("is_nullable"),
                        "default=" + row.getString("column_default"),
                        "identity=" + row.getString("identity_generation")));

        assertThat(columns).containsExactly(
                "id | bigint | null | nullable=NO | default=null | identity=BY DEFAULT",
                "email | character varying | 254 | nullable=NO | default=null | identity=null",
                "password_hash | character varying | 255 | nullable=NO | default=null | identity=null",
                "full_name | character varying | 100 | nullable=NO | default=null | identity=null",
                "role | character varying | 16 | nullable=NO | default=null | identity=null",
                "enabled | boolean | null | nullable=NO | default=true | identity=null",
                "created_at | timestamp with time zone | null | nullable=NO | default=null | identity=null",
                "updated_at | timestamp with time zone | null | nullable=NO | default=null | identity=null");
    }

    @Test
    void hasTheExpectedKeysAndCheckConstraints() {
        List<String> constraints = jdbc.queryForList("""
                SELECT conname || ' ' || pg_get_constraintdef(oid)
                FROM pg_constraint
                WHERE conrelid = 'app_user'::regclass AND contype IN ('p', 'u', 'c')
                ORDER BY conname
                """, String.class);

        assertThat(constraints).containsExactlyInAnyOrder(
                "app_user_pkey PRIMARY KEY (id)",
                "app_user_email_unique UNIQUE (email)",
                "app_user_email_lowercase CHECK (((email)::text = lower((email)::text)))",
                "app_user_email_format CHECK (((email)::text ~ '^[^@[:space:]]+@[^@[:space:]]+$'::text))",
                "app_user_password_hash_not_blank CHECK (((password_hash)::text <> ''::text))",
                "app_user_full_name_not_blank CHECK (((full_name)::text ~ '[^[:space:]]'::text))",
                "app_user_role_valid CHECK (((role)::text = ANY ((ARRAY['STUDENT'::character varying, 'ADMIN'::character varying])::text[])))",
                "app_user_updated_not_before_created CHECK ((updated_at >= created_at))");
    }

    // ---- Rules enforced by PostgreSQL, independently of Java ----

    @Test
    void acceptsAValidRowAndDefaultsEnabledToTrue() {
        insertUser("plain.sql@example.com", "STUDENT");

        assertThat(jdbc.queryForObject(
                        "SELECT enabled FROM app_user WHERE email = 'plain.sql@example.com'", Boolean.class))
                .isTrue();
    }

    @Test
    void rejectsAnExactDuplicateEmail() {
        insertUser("dup@example.com", "STUDENT");

        var error = assertRejected(() -> insertUser("dup@example.com", "ADMIN"), UNIQUE_VIOLATION);

        assertThat(error.constraint()).isEqualTo("app_user_email_unique");
    }

    @Test
    void rejectsACapitalizedVariantOfAnExistingEmail() {
        insertUser("case@example.com", "STUDENT");

        // A case variant can't even be stored: only normalized (lower-case) addresses are accepted,
        // so the unique constraint is effectively case-insensitive.
        var error = assertRejected(() -> insertUser("Case@Example.com", "STUDENT"), CHECK_VIOLATION);

        assertThat(error.constraint()).isEqualTo("app_user_email_lowercase");
    }

    @ParameterizedTest
    @ValueSource(strings = {"Upper@example.com", "UPPER@EXAMPLE.COM", "Ünïcode@example.com"})
    void rejectsEmailsThatAreNotLowerCase(String email) {
        var error = assertRejected(() -> insertUser(email, "STUDENT"), CHECK_VIOLATION);

        assertThat(error.constraint()).isEqualTo("app_user_email_lowercase");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "", "no-at-sign.example.com", "two@@example.com", "@example.com", "missing-domain@",
            " padded@example.com", "white space@example.com"})
    void rejectsMalformedEmails(String email) {
        var error = assertRejected(() -> insertUser(email, "STUDENT"), CHECK_VIOLATION);

        assertThat(error.constraint()).isEqualTo("app_user_email_format");
    }

    @ParameterizedTest
    @ValueSource(strings = {"SUPERUSER", "GUEST", "student", "Admin", ""})
    void rejectsRolesOtherThanStudentAndAdmin(String role) {
        var error = assertRejected(() -> insertUser("role.check@example.com", role), CHECK_VIOLATION);

        assertThat(error.constraint()).isEqualTo("app_user_role_valid");
    }

    @ParameterizedTest
    @ValueSource(strings = {"email", "password_hash", "full_name", "role", "enabled", "created_at", "updated_at"})
    void rejectsNullInEveryRequiredColumn(String column) {
        Map<String, String> row = validRowLiterals();
        row.put(column, "NULL");
        String sql = "INSERT INTO app_user (" + String.join(", ", row.keySet()) + ") "
                + "VALUES (" + String.join(", ", row.values()) + ")";

        var error = assertRejected(() -> jdbc.update(sql), NOT_NULL_VIOLATION);

        assertThat(error.column()).isEqualTo(column);
    }

    @Test
    void rejectsABlankFullName() {
        var error = assertRejected(() -> insertRow(Map.of("full_name", "'   '")), CHECK_VIOLATION);

        assertThat(error.constraint()).isEqualTo("app_user_full_name_not_blank");
    }

    @Test
    void rejectsAnEmptyPasswordHash() {
        var error = assertRejected(() -> insertRow(Map.of("password_hash", "''")), CHECK_VIOLATION);

        assertThat(error.constraint()).isEqualTo("app_user_password_hash_not_blank");
    }

    @Test
    void rejectsUpdatedAtBeforeCreatedAt() {
        var error = assertRejected(
                () -> insertRow(Map.of(
                        "created_at", "TIMESTAMPTZ '2026-11-10 15:30:00+00'",
                        "updated_at", "TIMESTAMPTZ '2026-11-10 15:29:59+00'")),
                CHECK_VIOLATION);

        assertThat(error.constraint()).isEqualTo("app_user_updated_not_before_created");
    }

    private void insertUser(String email, String role) {
        jdbc.update("""
                INSERT INTO app_user (email, password_hash, full_name, role, created_at, updated_at)
                VALUES (?, 'hash', 'Test User', ?, now(), now())
                """, email, role);
    }

    /** Inserts a valid row with some columns replaced by the given SQL literals. */
    private void insertRow(Map<String, String> overrides) {
        Map<String, String> row = validRowLiterals();
        row.putAll(overrides);
        jdbc.update("INSERT INTO app_user (" + String.join(", ", row.keySet()) + ") "
                + "VALUES (" + String.join(", ", row.values()) + ")");
    }

    /** Column name to SQL literal for a row that satisfies every constraint. */
    private static Map<String, String> validRowLiterals() {
        Map<String, String> row = new LinkedHashMap<>();
        row.put("email", "'literal@example.com'");
        row.put("password_hash", "'hash'");
        row.put("full_name", "'Literal Row'");
        row.put("role", "'STUDENT'");
        row.put("enabled", "TRUE");
        row.put("created_at", "TIMESTAMPTZ '2026-11-10 15:30:00+00'");
        row.put("updated_at", "TIMESTAMPTZ '2026-11-10 15:30:00+00'");
        return row;
    }
}

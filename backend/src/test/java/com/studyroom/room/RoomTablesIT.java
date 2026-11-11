package com.studyroom.room;

import static com.studyroom.support.PostgresError.CHECK_VIOLATION;
import static com.studyroom.support.PostgresError.FOREIGN_KEY_VIOLATION;
import static com.studyroom.support.PostgresError.INTEGRITY_CONSTRAINT_VIOLATION;
import static com.studyroom.support.PostgresError.NOT_NULL_VIOLATION;
import static com.studyroom.support.PostgresError.RESTRICT_VIOLATION;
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
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * The {@code room}, {@code seat} and {@code room_amenity} tables as Flyway creates them, exercised
 * with plain SQL.
 *
 * <p>These tests bypass JPA and the Java normalization entirely, so they prove the rules hold in
 * the database itself. Each test triggers at most one database error, because PostgreSQL aborts
 * the (rolled-back) test transaction after an error.
 */
@PostgresJpaTest
class RoomTablesIT {

    @Autowired
    private DataSource dataSource;

    private JdbcTemplate jdbc;

    @BeforeEach
    void createJdbcTemplate() {
        jdbc = new JdbcTemplate(dataSource);
    }

    // ---- Schema created by Flyway ----

    @Test
    void roomTableHasTheExpectedColumns() {
        assertThat(columnsOf("room")).containsExactly(
                "id | bigint | null | nullable=NO | default=null | identity=BY DEFAULT",
                "code | character varying | 20 | nullable=NO | default=null | identity=null",
                "name | character varying | 100 | nullable=NO | default=null | identity=null",
                "floor | smallint | null | nullable=NO | default=null | identity=null",
                "room_type | character varying | 16 | nullable=NO | default=null | identity=null",
                "description | character varying | 500 | nullable=YES | default=null | identity=null",
                "opens_at | time without time zone | null | nullable=NO | default=null | identity=null",
                "closes_at | time without time zone | null | nullable=NO | default=null | identity=null",
                "active | boolean | null | nullable=NO | default=true | identity=null",
                "created_at | timestamp with time zone | null | nullable=NO | default=null | identity=null",
                "updated_at | timestamp with time zone | null | nullable=NO | default=null | identity=null",
                "version | bigint | null | nullable=NO | default=0 | identity=null");
    }

    @Test
    void seatTableHasTheExpectedColumns() {
        assertThat(columnsOf("seat")).containsExactly(
                "id | bigint | null | nullable=NO | default=null | identity=BY DEFAULT",
                "room_id | bigint | null | nullable=NO | default=null | identity=null",
                "label | character varying | 10 | nullable=NO | default=null | identity=null",
                "has_power_outlet | boolean | null | nullable=NO | default=false | identity=null",
                "near_window | boolean | null | nullable=NO | default=false | identity=null",
                "active | boolean | null | nullable=NO | default=true | identity=null",
                "created_at | timestamp with time zone | null | nullable=NO | default=null | identity=null",
                "updated_at | timestamp with time zone | null | nullable=NO | default=null | identity=null",
                "version | bigint | null | nullable=NO | default=0 | identity=null");
    }

    @Test
    void roomAmenityTableHasTheExpectedColumns() {
        assertThat(columnsOf("room_amenity")).containsExactly(
                "room_id | bigint | null | nullable=NO | default=null | identity=null",
                "amenity | character varying | 32 | nullable=NO | default=null | identity=null");
    }

    @Test
    void hasTheExpectedKeysAndConstraints() {
        List<String> constraints = jdbc.queryForList("""
                SELECT conrelid::regclass::text || '.' || conname || ' (' || contype::text || ')'
                FROM pg_constraint
                WHERE conrelid IN ('room'::regclass, 'seat'::regclass, 'room_amenity'::regclass)
                  AND contype IN ('p', 'u', 'f', 'c')
                """, String.class);

        assertThat(constraints).containsExactlyInAnyOrder(
                "room.room_pkey (p)",
                "room.room_code_unique (u)",
                "room.room_code_format (c)",
                "room.room_name_not_blank (c)",
                "room.room_type_valid (c)",
                "room.room_description_not_blank (c)",
                "room.room_hours_valid (c)",
                "room.room_closes_before_midnight (c)",
                "room.room_updated_not_before_created (c)",
                "seat.seat_pkey (p)",
                "seat.seat_room_fk (f)",
                "seat.seat_room_label_unique (u)",
                "seat.seat_label_format (c)",
                "seat.seat_updated_not_before_created (c)",
                "room_amenity.room_amenity_pkey (p)",
                "room_amenity.room_amenity_room_fk (f)",
                "room_amenity.room_amenity_valid (c)");
    }

    @Test
    void foreignKeysReferenceRoomWithDeleteRestricted() {
        List<String> foreignKeys = jdbc.queryForList("""
                SELECT conname || ': ' || pg_get_constraintdef(oid)
                FROM pg_constraint
                WHERE contype = 'f' AND conrelid IN ('seat'::regclass, 'room_amenity'::regclass)
                ORDER BY conname
                """, String.class);

        assertThat(foreignKeys).containsExactly(
                "room_amenity_room_fk: FOREIGN KEY (room_id) REFERENCES room(id) ON DELETE RESTRICT",
                "seat_room_fk: FOREIGN KEY (room_id) REFERENCES room(id) ON DELETE RESTRICT");
    }

    @Test
    void hasExactlyTheIntendedIndexes() {
        // The primary key and unique constraint indexes, plus the one partial index for active seats.
        // Lookups by room_id use the (room_id, ...) indexes, so there's no separate foreign-key index.
        List<String> indexes = jdbc.queryForList("""
                SELECT indexdef FROM pg_indexes
                WHERE schemaname = current_schema() AND tablename IN ('room', 'seat', 'room_amenity')
                ORDER BY indexname
                """, String.class);

        assertThat(indexes).containsExactly(
                "CREATE UNIQUE INDEX room_amenity_pkey ON public.room_amenity USING btree (room_id, amenity)",
                "CREATE UNIQUE INDEX room_code_unique ON public.room USING btree (code)",
                "CREATE UNIQUE INDEX room_pkey ON public.room USING btree (id)",
                "CREATE INDEX seat_active_room_idx ON public.seat USING btree (room_id) WHERE active",
                "CREATE UNIQUE INDEX seat_pkey ON public.seat USING btree (id)",
                "CREATE UNIQUE INDEX seat_room_label_unique ON public.seat USING btree (room_id, label)");
    }

    @Test
    void seatHasTheTriggerThatKeepsItInItsRoom() {
        assertThat(jdbc.queryForList(
                        "SELECT tgname FROM pg_trigger WHERE tgrelid = 'seat'::regclass AND NOT tgisinternal",
                        String.class))
                .containsExactly("seat_room_id_immutable");
    }

    @Test
    void appliesColumnDefaults() {
        long roomId = insertRoom("DEF-1");
        long seatId = insertSeat(roomId, "A1");

        assertThat(jdbc.queryForMap("SELECT active, version FROM room WHERE id = ?", roomId))
                .containsExactlyInAnyOrderEntriesOf(Map.of("active", true, "version", 0L));
        assertThat(jdbc.queryForMap(
                        "SELECT has_power_outlet, near_window, active, version FROM seat WHERE id = ?", seatId))
                .containsExactlyInAnyOrderEntriesOf(Map.of(
                        "has_power_outlet", false, "near_window", false, "active", true, "version", 0L));
    }

    // ---- room ----

    @ParameterizedTest
    @ValueSource(strings = {"LOUNGE", "quiet", "Group", ""})
    void rejectsUnknownRoomTypes(String roomType) {
        var error = assertRejected(() -> insertRoom(Map.of("room_type", "'" + roomType + "'")), CHECK_VIOLATION);

        assertThat(error.constraint()).isEqualTo("room_type_valid");
    }

    @ParameterizedTest
    @CsvSource({"08:00, 08:00", "22:00, 08:00", "12:00, 11:59"})
    void rejectsClosingTimesThatAreNotAfterOpeningTimes(String opensAt, String closesAt) {
        var error = assertRejected(
                () -> insertRoom(Map.of("opens_at", "TIME '" + opensAt + "'", "closes_at", "TIME '" + closesAt + "'")),
                CHECK_VIOLATION);

        assertThat(error.constraint()).isEqualTo("room_hours_valid");
    }

    @Test
    void rejectsClosingAtMidnight() {
        // TIME '24:00' is valid in PostgreSQL but means the next day, and LocalTime can't represent it.
        var error = assertRejected(() -> insertRoom(Map.of("closes_at", "TIME '24:00'")), CHECK_VIOLATION);

        assertThat(error.constraint()).isEqualTo("room_closes_before_midnight");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "code", "name", "floor", "room_type", "opens_at", "closes_at",
            "active", "created_at", "updated_at", "version"})
    void rejectsNullInEveryRequiredRoomColumn(String column) {
        var error = assertRejected(() -> insertRoom(Map.of(column, "NULL")), NOT_NULL_VIOLATION);

        assertThat(error.column()).isEqualTo(column);
    }

    @Test
    void acceptsARoomWithoutDescription() {
        long id = insertRoom("NO-DESC");

        assertThat(jdbc.queryForObject("SELECT description FROM room WHERE id = ?", String.class, id)).isNull();
    }

    @ParameterizedTest
    @ValueSource(strings = {"l2-q03", "L2 Q03", "", "-L2", "L2-", "L2--Q03", "L2_Q03"})
    void rejectsMalformedRoomCodes(String code) {
        var error = assertRejected(() -> insertRoom(code), CHECK_VIOLATION);

        assertThat(error.constraint()).isEqualTo("room_code_format");
    }

    @Test
    void rejectsADuplicateRoomCode() {
        insertRoom("DUP-1");

        var error = assertRejected(() -> insertRoom("DUP-1"), UNIQUE_VIOLATION);

        assertThat(error.constraint()).isEqualTo("room_code_unique");
    }

    @Test
    void rejectsABlankRoomName() {
        var error = assertRejected(() -> insertRoom(Map.of("name", "'   '")), CHECK_VIOLATION);

        assertThat(error.constraint()).isEqualTo("room_name_not_blank");
    }

    @Test
    void rejectsABlankDescription() {
        var error = assertRejected(() -> insertRoom(Map.of("description", "'  '")), CHECK_VIOLATION);

        assertThat(error.constraint()).isEqualTo("room_description_not_blank");
    }

    // ---- seat ----

    @ParameterizedTest
    @ValueSource(strings = {
            "room_id", "label", "has_power_outlet", "near_window", "active", "created_at", "updated_at", "version"})
    void rejectsNullInEveryRequiredSeatColumn(String column) {
        long roomId = insertRoom("SEAT-NN");
        Map<String, String> row = validSeatLiterals(roomId);
        row.put(column, "NULL");

        var error = assertRejected(() -> insert("seat", row), NOT_NULL_VIOLATION);

        assertThat(error.column()).isEqualTo(column);
    }

    @Test
    void rejectsASeatWhoseRoomDoesNotExist() {
        var error = assertRejected(() -> insertSeat(Long.MAX_VALUE, "A1"), FOREIGN_KEY_VIOLATION);

        assertThat(error.constraint()).isEqualTo("seat_room_fk");
    }

    @Test
    void rejectsADuplicateLabelInTheSameRoom() {
        long roomId = insertRoom("LBL-1");
        insertSeat(roomId, "A1");

        var error = assertRejected(() -> insertSeat(roomId, "A1"), UNIQUE_VIOLATION);

        assertThat(error.constraint()).isEqualTo("seat_room_label_unique");
    }

    @Test
    void allowsTheSameLabelInDifferentRooms() {
        insertSeat(insertRoom("LBL-2"), "A1");
        insertSeat(insertRoom("LBL-3"), "A1");

        assertThat(jdbc.queryForObject(
                        "SELECT count(*) FROM seat s JOIN room r ON r.id = s.room_id WHERE r.code IN ('LBL-2', 'LBL-3')",
                        Integer.class))
                .isEqualTo(2);
    }

    @ParameterizedTest
    @ValueSource(strings = {"a1", "A 1", "", "-A1", "A1-", "A--1", "A_1"})
    void rejectsMalformedSeatLabels(String label) {
        long roomId = insertRoom("LBL-FMT");

        var error = assertRejected(() -> insertSeat(roomId, label), CHECK_VIOLATION);

        assertThat(error.constraint()).isEqualTo("seat_label_format");
    }

    @Test
    void aSeatCannotBeMovedToAnotherRoom() {
        long seatId = insertSeat(insertRoom("MOVE-1"), "A1");
        long otherRoomId = insertRoom("MOVE-2");

        var error = assertRejected(
                () -> jdbc.update("UPDATE seat SET room_id = ? WHERE id = ?", otherRoomId, seatId),
                INTEGRITY_CONSTRAINT_VIOLATION);

        assertThat(error.constraint()).isEqualTo("seat_room_id_immutable");
    }

    @Test
    void aSeatCanStillBeUpdatedInPlace() {
        long seatId = insertSeat(insertRoom("MOVE-3"), "A1");

        int updated = jdbc.update("""
                UPDATE seat SET label = 'A9', active = FALSE, room_id = room_id, version = version + 1
                WHERE id = ?
                """, seatId);

        assertThat(updated).isEqualTo(1);
        assertThat(jdbc.queryForMap("SELECT label, active FROM seat WHERE id = ?", seatId))
                .containsExactlyInAnyOrderEntriesOf(Map.of("label", "A9", "active", false));
    }

    @Test
    void aRoomWithSeatsCannotBeDeleted() {
        long roomId = insertRoom("DEL-1");
        insertSeat(roomId, "A1");

        var error = assertRejected(() -> jdbc.update("DELETE FROM room WHERE id = ?", roomId), RESTRICT_VIOLATION);

        assertThat(error.constraint()).isEqualTo("seat_room_fk");
    }

    // ---- room_amenity ----

    @Test
    void aRoomCanHaveSeveralAmenities() {
        long roomId = insertRoom("AMEN-1");
        insertAmenity(roomId, "WHITEBOARD");
        insertAmenity(roomId, "PROJECTOR");
        insertAmenity(roomId, "DISPLAY_SCREEN");
        insertAmenity(roomId, "MONITOR");

        assertThat(jdbc.queryForObject("SELECT count(*) FROM room_amenity WHERE room_id = ?", Integer.class, roomId))
                .isEqualTo(4);
    }

    @Test
    void rejectsTheSameAmenityTwiceForOneRoom() {
        long roomId = insertRoom("AMEN-2");
        insertAmenity(roomId, "WHITEBOARD");

        var error = assertRejected(() -> insertAmenity(roomId, "WHITEBOARD"), UNIQUE_VIOLATION);

        assertThat(error.constraint()).isEqualTo("room_amenity_pkey");
    }

    @ParameterizedTest
    @ValueSource(strings = {"COFFEE_MACHINE", "whiteboard", "Projector", ""})
    void rejectsUnknownAmenities(String amenity) {
        long roomId = insertRoom("AMEN-3");

        var error = assertRejected(() -> insertAmenity(roomId, amenity), CHECK_VIOLATION);

        assertThat(error.constraint()).isEqualTo("room_amenity_valid");
    }

    @Test
    void rejectsAnAmenityWithoutAnAmenityValue() {
        long roomId = insertRoom("AMEN-4");

        var error = assertRejected(
                () -> jdbc.update("INSERT INTO room_amenity (room_id, amenity) VALUES (?, NULL)", roomId),
                NOT_NULL_VIOLATION);

        assertThat(error.column()).isEqualTo("amenity");
    }

    @Test
    void rejectsAnAmenityForAMissingRoom() {
        var error = assertRejected(() -> insertAmenity(Long.MAX_VALUE, "PROJECTOR"), FOREIGN_KEY_VIOLATION);

        assertThat(error.constraint()).isEqualTo("room_amenity_room_fk");
    }

    @Test
    void aRoomWithAmenitiesCannotBeDeletedDirectly() {
        long roomId = insertRoom("AMEN-5");
        insertAmenity(roomId, "MONITOR");

        var error = assertRejected(() -> jdbc.update("DELETE FROM room WHERE id = ?", roomId), RESTRICT_VIOLATION);

        assertThat(error.constraint()).isEqualTo("room_amenity_room_fk");
    }

    // ---- helpers ----

    private List<String> columnsOf(String table) {
        return jdbc.query("""
                SELECT column_name, data_type, character_maximum_length, is_nullable, column_default,
                       identity_generation
                FROM information_schema.columns
                WHERE table_schema = current_schema() AND table_name = ?
                ORDER BY ordinal_position
                """,
                (row, rowNumber) -> String.join(" | ",
                        row.getString("column_name"),
                        row.getString("data_type"),
                        String.valueOf(row.getObject("character_maximum_length")),
                        "nullable=" + row.getString("is_nullable"),
                        "default=" + row.getString("column_default"),
                        "identity=" + row.getString("identity_generation")),
                table);
    }

    private long insertRoom(String code) {
        return jdbc.queryForObject("""
                INSERT INTO room (code, name, floor, room_type, opens_at, closes_at, created_at, updated_at)
                VALUES (?, 'SQL Room', 1, 'QUIET', TIME '08:00', TIME '22:00', now(), now())
                RETURNING id
                """, Long.class, code);
    }

    /** Inserts a valid room with some columns replaced by the given SQL literals. */
    private void insertRoom(Map<String, String> overrides) {
        Map<String, String> row = validRoomLiterals();
        row.putAll(overrides);
        insert("room", row);
    }

    private long insertSeat(long roomId, String label) {
        return jdbc.queryForObject(
                "INSERT INTO seat (room_id, label, created_at, updated_at) VALUES (?, ?, now(), now()) RETURNING id",
                Long.class, roomId, label);
    }

    private void insertAmenity(long roomId, String amenity) {
        jdbc.update("INSERT INTO room_amenity (room_id, amenity) VALUES (?, ?)", roomId, amenity);
    }

    private void insert(String table, Map<String, String> literals) {
        jdbc.update("INSERT INTO " + table + " (" + String.join(", ", literals.keySet()) + ") "
                + "VALUES (" + String.join(", ", literals.values()) + ")");
    }

    /** Column name to SQL literal for a room that satisfies every constraint. */
    private static Map<String, String> validRoomLiterals() {
        Map<String, String> row = new LinkedHashMap<>();
        row.put("code", "'LIT-1'");
        row.put("name", "'Literal Room'");
        row.put("floor", "1");
        row.put("room_type", "'QUIET'");
        row.put("opens_at", "TIME '08:00'");
        row.put("closes_at", "TIME '22:00'");
        row.put("active", "TRUE");
        row.put("created_at", "TIMESTAMPTZ '2026-11-10 15:30:00+00'");
        row.put("updated_at", "TIMESTAMPTZ '2026-11-10 15:30:00+00'");
        row.put("version", "0");
        return row;
    }

    /** Column name to SQL literal for a seat that satisfies every constraint. */
    private static Map<String, String> validSeatLiterals(long roomId) {
        Map<String, String> row = new LinkedHashMap<>();
        row.put("room_id", Long.toString(roomId));
        row.put("label", "'A1'");
        row.put("has_power_outlet", "FALSE");
        row.put("near_window", "FALSE");
        row.put("active", "TRUE");
        row.put("created_at", "TIMESTAMPTZ '2026-11-10 15:30:00+00'");
        row.put("updated_at", "TIMESTAMPTZ '2026-11-10 15:30:00+00'");
        row.put("version", "0");
        return row;
    }
}

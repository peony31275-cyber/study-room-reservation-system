package com.studyroom.room;

import java.util.Locale;

/**
 * The rules administrators' room and seat input must follow, as constants for the request DTOs'
 * validation annotations. They match the rules PostgreSQL enforces itself (migration V2), so valid
 * input never reaches a database constraint, and an entity never sees input it would reject.
 *
 * <p>Every message is spelled out rather than taken from Hibernate Validator's bundles, so it's the
 * same English text whatever the JVM's locale. No message contains a rejected value.
 */
final class RoomInputRules {

    /**
     * Room codes and seat labels: letters and digits, with single hyphens between them, as the
     * {@code room_code_format} and {@code seat_label_format} checks require once upper-cased.
     *
     * <ul>
     *   <li>It's checked on the normalized value, which is upper-case already. It's written
     *       case-insensitively anyway, because the API documentation shows this very pattern, and
     *       clients may send codes in any case.</li>
     *   <li>The empty string matches too, so that a blank value is reported once, by the length
     *       rule.</li>
     * </ul>
     */
    static final String IDENTIFIER = "([A-Za-z0-9]+(-[A-Za-z0-9]+)*)?";
    static final String CODE_FORMAT =
            "may contain only letters and digits, with single hyphens between them, such as L2-Q03";
    static final String LABEL_FORMAT =
            "may contain only letters and digits, with single hyphens between them, such as A12";

    /*
     * Lengths are checked once surrounding whitespace is removed. A required text that's blank is
     * then empty, so the minimum length of 1 reports it. One @Size per field also gives the API
     * documentation exact minLength and maxLength values.
     */
    static final int CODE_MAX_LENGTH = 20;
    static final String CODE_LENGTH = "must be 1 to " + CODE_MAX_LENGTH + " characters long";
    static final int LABEL_MAX_LENGTH = 10;
    static final String LABEL_LENGTH = "must be 1 to " + LABEL_MAX_LENGTH + " characters long";
    static final int NAME_MAX_LENGTH = 100;
    static final String NAME_LENGTH = "must be 1 to " + NAME_MAX_LENGTH + " characters long";
    static final int DESCRIPTION_MAX_LENGTH = 500;
    static final String DESCRIPTION_TOO_LONG = "must be at most " + DESCRIPTION_MAX_LENGTH + " characters";

    /** No Unicode control characters (category Cc), such as NUL, tabs or line breaks. */
    static final String SINGLE_LINE = "\\P{Cc}*";
    static final String SINGLE_LINE_MESSAGE = "must not contain control characters, such as line breaks or tabs";
    /** Like {@link #SINGLE_LINE}, but line breaks are allowed. */
    static final String MULTI_LINE = "[\\P{Cc}\\r\\n]*";
    static final String MULTI_LINE_MESSAGE = "must not contain control characters other than line breaks";

    /**
     * The floors a room can be on. The column (a {@code SMALLINT}) would take far more, but a
     * building with a floor outside this range is far more likely a typing error.
     */
    static final int LOWEST_FLOOR = -10;
    static final int HIGHEST_FLOOR = 200;
    static final String FLOOR_MESSAGE = "must be between " + LOWEST_FLOOR + " and " + HIGHEST_FLOOR;

    /** The most seats one request may create. They're all created in one transaction, or none is. */
    static final int MAX_NEW_SEATS = 200;
    static final String NEW_SEATS_MESSAGE = "must list 1 to " + MAX_NEW_SEATS + " seats";

    static final String REQUIRED = "must not be null";
    static final String VERSION_MESSAGE = "must not be negative";

    // ---- The same rules for the API documentation, which describes what clients may send ----

    static final String CODE_DOC = "Unique among rooms. Letters and digits, with single hyphens between them; "
            + "any case, stored upper-case. Surrounding whitespace is removed.";
    static final String LABEL_DOC = "Unique within the room, retired seats included. Letters and digits, with single "
            + "hyphens between them; any case, stored upper-case. Surrounding whitespace is removed.";
    static final String NAME_DOC = "One line, without control characters. Surrounding whitespace is removed.";
    static final String DESCRIPTION_DOC = "Line breaks are allowed, other control characters aren't. Surrounding "
            + "whitespace is removed.";

    private RoomInputRules() {
    }

    /**
     * Normalizes a room code or seat label exactly like {@link Room#normalizeCode} and
     * {@link Seat#normalizeLabel}: surrounding whitespace removed, upper-cased with
     * {@code Locale.ROOT}. Unlike those, it accepts {@code null} and blank values (blank becomes
     * empty), which validation decides about.
     */
    static String normalizeIdentifier(String value) {
        return value == null ? null : value.strip().toUpperCase(Locale.ROOT);
    }

    /** Removes surrounding whitespace; {@code null} stays {@code null}. */
    static String strip(String value) {
        return value == null ? null : value.strip();
    }
}

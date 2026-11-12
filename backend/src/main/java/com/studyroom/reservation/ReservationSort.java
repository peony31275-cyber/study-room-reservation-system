package com.studyroom.reservation;

import java.util.Objects;
import org.springframework.data.domain.Sort;

/**
 * The order of reservation lists: one allow-listed field and a direction. Ties are broken by id in
 * the same direction, so the order is total, pages never overlap or skip a reservation, and of two
 * reservations with the same start, the later booking comes first in a newest-first list.
 *
 * <p>The client's text never reaches a query: it only selects one of the {@link Field} constants,
 * and Spring Data renders the {@code ORDER BY} from the entity attribute behind it.
 */
record ReservationSort(Field field, Sort.Direction direction) {

    /** The values the {@code sort} parameter accepts, matched against the whole value. */
    static final String PATTERN = "(startTime|createdAt)(,(asc|desc))?";
    static final String INVALID_MESSAGE = "must be startTime or createdAt, optionally followed by ,asc or ,desc";
    /** Newest first: the latest start at the top. */
    static final String DEFAULT = "startTime,desc";

    /** The sortable fields: how the API names them, and the {@link Reservation} attribute behind each. */
    enum Field {
        START_TIME("startTime"),
        CREATED_AT("createdAt");

        private final String attribute;

        Field(String attribute) {
            this.attribute = attribute;
        }
    }

    ReservationSort {
        Objects.requireNonNull(field, "field must not be null");
        Objects.requireNonNull(direction, "direction must not be null");
    }

    /**
     * Parses a {@code sort} parameter that matches {@link #PATTERN}; the controllers reject other
     * values before they get here. A field without a direction sorts ascending.
     *
     * @throws IllegalArgumentException if the value doesn't match
     */
    static ReservationSort parse(String value) {
        int comma = value.indexOf(',');
        String fieldName = comma < 0 ? value : value.substring(0, comma);
        String directionName = comma < 0 ? "asc" : value.substring(comma + 1);
        Field field = switch (fieldName) {
            case "startTime" -> Field.START_TIME;
            case "createdAt" -> Field.CREATED_AT;
            default -> throw new IllegalArgumentException("Unsupported sort field");
        };
        Sort.Direction direction = switch (directionName) {
            case "asc" -> Sort.Direction.ASC;
            case "desc" -> Sort.Direction.DESC;
            default -> throw new IllegalArgumentException("Unsupported sort direction");
        };
        return new ReservationSort(field, direction);
    }

    /** The Spring Data sort: the chosen attribute, then the id, both in the chosen direction. */
    Sort toSort() {
        return Sort.by(direction, field.attribute).and(Sort.by(direction, "id"));
    }
}

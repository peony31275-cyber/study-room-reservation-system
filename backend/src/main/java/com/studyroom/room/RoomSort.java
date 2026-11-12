package com.studyroom.room;

import java.util.Objects;
import org.springframework.data.domain.Sort;

/**
 * The order of room search results: one allow-listed field and a direction. Ties are always broken
 * by id, ascending, so the order is total and consecutive pages never overlap or skip a room.
 *
 * <p>The client's text never reaches a query. It only selects one of the {@link Field} constants,
 * each naming a {@link Room} attribute, and Spring Data renders the {@code ORDER BY} from those.
 */
record RoomSort(Field field, Sort.Direction direction) {

    /**
     * The values the {@code sort} parameter accepts, matched against the whole value: a field,
     * optionally followed by {@code ,asc} or {@code ,desc}. Lower case only.
     */
    static final String PATTERN = "(name|code|floor|type)(,(asc|desc))?";
    static final String INVALID_MESSAGE = "must be name, code, floor or type, optionally followed by ,asc or ,desc";
    static final String DEFAULT = "code";

    /** The sortable fields: how the API names them, and the entity attribute behind each. */
    enum Field {
        NAME("name", "name"),
        CODE("code", "code"),
        FLOOR("floor", "floor"),
        TYPE("type", "type");

        private final String parameter;
        private final String attribute;

        Field(String parameter, String attribute) {
            this.parameter = parameter;
            this.attribute = attribute;
        }

        /** The field's name in the {@code sort} parameter. */
        String parameter() {
            return parameter;
        }
    }

    RoomSort {
        Objects.requireNonNull(field, "field must not be null");
        Objects.requireNonNull(direction, "direction must not be null");
    }

    /**
     * Parses a {@code sort} parameter that matches {@link #PATTERN}; the controller rejects other
     * values before they get here.
     *
     * @throws IllegalArgumentException if the value doesn't match
     */
    static RoomSort parse(String value) {
        int comma = value.indexOf(',');
        String fieldName = comma < 0 ? value : value.substring(0, comma);
        String directionName = comma < 0 ? "asc" : value.substring(comma + 1);
        Field field = null;
        for (Field candidate : Field.values()) {
            if (candidate.parameter.equals(fieldName)) {
                field = candidate;
            }
        }
        if (field == null) {
            throw new IllegalArgumentException("Unsupported sort field");
        }
        Sort.Direction direction = switch (directionName) {
            case "asc" -> Sort.Direction.ASC;
            case "desc" -> Sort.Direction.DESC;
            default -> throw new IllegalArgumentException("Unsupported sort direction");
        };
        return new RoomSort(field, direction);
    }

    /** The Spring Data sort: the chosen attribute in the chosen direction, then id ascending. */
    Sort toSort() {
        return Sort.by(direction, field.attribute).and(Sort.by(Sort.Direction.ASC, "id"));
    }
}

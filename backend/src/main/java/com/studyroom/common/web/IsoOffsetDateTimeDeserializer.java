package com.studyroom.common.web;

import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.ValueDeserializer;

/**
 * Reads an {@link OffsetDateTime} from an ISO-8601 string with an explicit UTC offset, such as
 * {@code 2026-11-20T10:00:00-08:00} or {@code 2026-11-20T18:00:00Z}, and from nothing else.
 *
 * <p>Jackson's own deserializer also takes a JSON number, as seconds since the epoch, which says
 * nothing about the offset the client meant and is easy to send by mistake (milliseconds read as
 * seconds land thousands of years ahead). This one refuses it, as it refuses a string without an
 * offset. A refusal is a {@code MismatchedInputException} for the member, which the API answers with
 * 400 {@code MALFORMED_REQUEST}: "Field 'startTime' must be an ISO-8601 timestamp." The value itself
 * is never quoted back.
 */
public final class IsoOffsetDateTimeDeserializer extends ValueDeserializer<OffsetDateTime> {

    @Override
    public OffsetDateTime deserialize(JsonParser parser, DeserializationContext context) {
        if (!parser.hasToken(JsonToken.VALUE_STRING)) {
            return (OffsetDateTime) context.handleUnexpectedToken(OffsetDateTime.class, parser);
        }
        String text = parser.getString();
        try {
            return OffsetDateTime.parse(text, DateTimeFormatter.ISO_OFFSET_DATE_TIME);
        } catch (DateTimeParseException notOffsetDateTime) {
            return (OffsetDateTime) context.handleWeirdStringValue(OffsetDateTime.class, text,
                    "expected an ISO-8601 timestamp with an offset");
        }
    }
}

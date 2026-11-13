package com.studyroom.availability;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.core.JacksonException;

/**
 * The cache's keys and stored format, without Redis: equal instants make one key whatever their
 * offsets, different intervals never share one, nothing but the room and the instants is in a key,
 * and the stored JSON is exactly what it was when its version, {@code v1}, was set. A change to the
 * format (to {@link RoomAvailabilityResponse}, say) fails here until the version is raised with it.
 */
class AvailabilityCacheFormatTest {

    private static final Instant TEN = Instant.parse("2026-11-20T18:00:00Z");
    private static final Instant NOON = Instant.parse("2026-11-20T20:00:00Z");

    @Test
    void theSameInstantsMakeOneKeyWhateverTheOffsetsTheyWereWrittenWith() {
        Set<String> keys = new HashSet<>();
        for (String start : List.of("2026-11-20T10:00:00-08:00", "2026-11-20T18:00:00Z", "2026-11-20T23:30:00+05:30",
                "2026-11-21T08:00:00+14:00", "2026-11-20T06:00:00-12:00")) {
            keys.add(AvailabilityCache.entryKey(42, OffsetDateTime.parse(start).toInstant(), NOON));
        }

        assertThat(keys).containsExactly("studyroom:availability:v1:{room:42}:1795197600:1795204800");
        assertThat(AvailabilityCache.entryKey(42, OffsetDateTime.parse("2026-11-21T02:00:00+08:00").toInstant(), NOON))
                .isEqualTo(AvailabilityCache.entryKey(42, TEN, NOON));
    }

    @Test
    void differentIntervalsAndDifferentRoomsNeverShareAKey() {
        Set<String> keys = new HashSet<>();
        long[] seconds = {0, 1, 12, 123, 1_795_284_000, 1_795_291_200};
        for (long room : new long[] {1, 2, 12, 123}) {
            for (long start : seconds) {
                for (long end : seconds) {
                    keys.add(AvailabilityCache.entryKey(room, Instant.ofEpochSecond(start), Instant.ofEpochSecond(end)));
                }
            }
        }

        assertThat(keys).as("one key for each room and interval").hasSize(4 * seconds.length * seconds.length);
        assertThat(AvailabilityCache.entryKey(1, Instant.ofEpochSecond(1, 1), NOON))
                .as("an instant's nanoseconds are part of its key")
                .isEqualTo("studyroom:availability:v1:{room:1}:1.000000001:1795204800")
                .isNotEqualTo(AvailabilityCache.entryKey(1, Instant.ofEpochSecond(1), NOON));
        assertThat(AvailabilityCache.epochSeconds(Instant.ofEpochSecond(-2, 500_000_000))).isEqualTo("-2.500000000");
    }

    @Test
    void aKeyHoldsTheRoomAndTheInstantsOnlyAndStaysShort() {
        String longest = AvailabilityCache.entryKey(Long.MAX_VALUE, Instant.MAX, Instant.MAX);

        assertThat(AvailabilityCache.generationKey(42)).isEqualTo("studyroom:availability:v1:{room:42}:generation");
        assertThat(longest).hasSizeLessThan(120);
        assertThat(AvailabilityCache.entryKey(42, TEN, NOON)).matches("studyroom:availability:v1:\\{room:42}:\\d+:\\d+");
    }

    @Test
    void theStoredFormatIsPinnedToItsVersion() {
        AvailabilityCache.Entry entry = new AvailabilityCache.Entry("0f1e2d3c4b5a6978", availability());

        String json = AvailabilityCache.JSON.writeValueAsString(entry);

        assertThat(AvailabilityCache.KEY_PREFIX).isEqualTo("studyroom:availability:v1:");
        assertThat(json).isEqualTo("""
                {"generation":"0f1e2d3c4b5a6978","availability":{"response":{"roomId":42,"roomCode":"Q03",\
                "roomName":"Quiet Room 3","startTime":"2026-11-20T18:00:00Z","endTime":"2026-11-20T20:00:00Z",\
                "activeSeats":3,"availableSeats":[{"id":7,"label":"A2","hasPowerOutlet":true,"nearWindow":false},\
                {"id":9,"label":"A10","hasPowerOutlet":false,"nearWindow":true}]},"opensAt":"08:00:00","closesAt":"22:00:00"}}""");
        assertThat(AvailabilityCache.JSON.readValue(json, AvailabilityCache.Entry.class)).isEqualTo(entry);
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {
            "{\"generation\":\"g\",\"availability\":{\"response\":{},\"opensAt\":\"08:00\",\"closesAt\":\"22:00\"},\"extra\":1}",
            "{\"generation\":\"g\"}",
            "{\"generation\":\"g\",\"availability\":null}",
            "not json"})
    void anEntryThatDoesntMatchTheFormatExactlyIsUnreadable(String stored) {
        assertThatThrownBy(() -> AvailabilityCache.JSON.readValue(stored, AvailabilityCache.Entry.class))
                .isInstanceOf(JacksonException.class);
    }

    @Test
    void aMissingSeatMemberIsUnreadableToo() {
        String json = AvailabilityCache.JSON.writeValueAsString(new AvailabilityCache.Entry("g", availability()))
                .replace(",\"nearWindow\":false", "");

        assertThatThrownBy(() -> AvailabilityCache.JSON.readValue(json, AvailabilityCache.Entry.class))
                .isInstanceOf(JacksonException.class);
    }

    private static Availability availability() {
        return new Availability(new RoomAvailabilityResponse(42, "Q03", "Quiet Room 3", TEN, NOON, 3, List.of(
                new AvailableSeatResponse(7, "A2", true, false), new AvailableSeatResponse(9, "A10", false, true))),
                LocalTime.of(8, 0), LocalTime.of(22, 0));
    }
}

package com.studyroom.room;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;

import java.time.LocalTime;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

/** Unit tests for the {@link Seat} entity's own rules; no database involved. */
class SeatTest {

    private final Room room = new Room("Q1", "Quiet Room", 1, RoomType.QUIET, LocalTime.of(8, 0), LocalTime.of(22, 0));

    @Test
    void normalizesTheLabelByTrimmingAndUpperCasing() {
        assertThat(Seat.normalizeLabel(" b12 ")).isEqualTo("B12");
    }

    @Test
    void newSeatBelongsToItsRoomIsActiveAndKeepsItsFeatures() {
        Seat seat = new Seat(room, " a1 ", true, false);

        assertThat(seat.getRoom()).isSameAs(room);
        assertThat(seat.getLabel()).isEqualTo("A1");
        assertThat(seat.hasPowerOutlet()).isTrue();
        assertThat(seat.isNearWindow()).isFalse();
        assertThat(seat.isActive()).isTrue();
        assertThat(seat.getVersion()).isZero();
    }

    @Test
    void cannotExistWithoutARoom() {
        assertThatNullPointerException().isThrownBy(() -> new Seat(null, "A1", false, false));
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"  "})
    void rejectsBlankLabels(String label) {
        assertThatIllegalArgumentException().isThrownBy(() -> new Seat(room, label, false, false));
    }

    @Test
    void relabelingNormalizesAndKeepsTheRoom() {
        Seat seat = new Seat(room, "A1", false, false);

        seat.relabel(" a2 ");

        assertThat(seat.getLabel()).isEqualTo("A2");
        assertThat(seat.getRoom()).isSameAs(room);
    }

    @Test
    void canBeRetiredAndReactivated() {
        Seat seat = new Seat(room, "A1", false, false);

        seat.deactivate();
        assertThat(seat.isActive()).isFalse();

        seat.activate();
        assertThat(seat.isActive()).isTrue();
    }

    @Test
    void changesFeatures() {
        Seat seat = new Seat(room, "A1", false, false);

        seat.changeFeatures(true, true);

        assertThat(seat.hasPowerOutlet()).isTrue();
        assertThat(seat.isNearWindow()).isTrue();
    }
}

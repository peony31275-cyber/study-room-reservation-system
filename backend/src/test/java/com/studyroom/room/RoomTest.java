package com.studyroom.room;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.LocalTime;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

/** Unit tests for the {@link Room} entity's own rules; no database involved. */
class RoomTest {

    private static final LocalTime EIGHT = LocalTime.of(8, 0);
    private static final LocalTime TWENTY_TWO = LocalTime.of(22, 0);

    @Test
    void normalizesTheCodeByTrimmingAndUpperCasing() {
        assertThat(Room.normalizeCode("  l2-q03 ")).isEqualTo("L2-Q03");
    }

    @Test
    void newRoomIsActiveWithoutAmenitiesAndHasNormalizedValues() {
        Room room = new Room(" l2-q03 ", "  Quiet Room 3 ", 2, RoomType.QUIET, EIGHT, TWENTY_TWO);

        assertThat(room.getCode()).isEqualTo("L2-Q03");
        assertThat(room.getName()).isEqualTo("Quiet Room 3");
        assertThat(room.getFloor()).isEqualTo(2);
        assertThat(room.getType()).isEqualTo(RoomType.QUIET);
        assertThat(room.getOpensAt()).isEqualTo(EIGHT);
        assertThat(room.getClosesAt()).isEqualTo(TWENTY_TWO);
        assertThat(room.getDescription()).isNull();
        assertThat(room.isActive()).isTrue();
        assertThat(room.getAmenities()).isEmpty();
        assertThat(room.getVersion()).isZero();
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"  "})
    void rejectsBlankCodeAndName(String blank) {
        assertThatIllegalArgumentException()
                .isThrownBy(() -> new Room(blank, "Name", 1, RoomType.GROUP, EIGHT, TWENTY_TWO))
                .withMessageContaining("code");
        assertThatIllegalArgumentException()
                .isThrownBy(() -> new Room("G1", blank, 1, RoomType.GROUP, EIGHT, TWENTY_TWO))
                .withMessageContaining("name");
    }

    @Test
    void rejectsMissingTypeAndHours() {
        assertThatNullPointerException().isThrownBy(() -> new Room("G1", "Name", 1, null, EIGHT, TWENTY_TWO));
        assertThatNullPointerException().isThrownBy(() -> new Room("G1", "Name", 1, RoomType.GROUP, null, TWENTY_TWO));
        assertThatNullPointerException().isThrownBy(() -> new Room("G1", "Name", 1, RoomType.GROUP, EIGHT, null));
    }

    @Test
    void rejectsOpeningHoursThatDoNotEndAfterTheyStart() {
        assertThatIllegalArgumentException()
                .isThrownBy(() -> new Room("G1", "Name", 1, RoomType.GROUP, EIGHT, EIGHT));
        assertThatIllegalArgumentException()
                .isThrownBy(() -> new Room("G1", "Name", 1, RoomType.GROUP, TWENTY_TWO, EIGHT));

        Room room = new Room("G1", "Name", 1, RoomType.GROUP, EIGHT, TWENTY_TWO);
        assertThatIllegalArgumentException().isThrownBy(() -> room.changeOpeningHours(TWENTY_TWO, EIGHT));
        assertThat(room.getOpensAt()).as("unchanged after a rejected update").isEqualTo(EIGHT);
    }

    @Test
    void rejectsFloorsOutsideTheSmallintRange() {
        assertThatIllegalArgumentException()
                .isThrownBy(() -> new Room("G1", "Name", 40_000, RoomType.GROUP, EIGHT, TWENTY_TWO));
        assertThat(new Room("B1", "Basement", -1, RoomType.QUIET, EIGHT, TWENTY_TWO).getFloor()).isEqualTo(-1);
    }

    @Test
    void blankDescriptionIsStoredAsNoDescription() {
        Room room = new Room("G1", "Name", 1, RoomType.GROUP, EIGHT, TWENTY_TWO);

        room.changeDescription("  Bright corner room  ");
        assertThat(room.getDescription()).isEqualTo("Bright corner room");

        room.changeDescription("   ");
        assertThat(room.getDescription()).isNull();
    }

    @Test
    void amenitiesBehaveLikeASetAndAreReturnedAsAnOrderedSnapshot() {
        Room room = new Room("G1", "Name", 1, RoomType.GROUP, EIGHT, TWENTY_TWO);

        assertThat(room.addAmenity(Amenity.MONITOR)).isTrue();
        assertThat(room.addAmenity(Amenity.WHITEBOARD)).isTrue();
        assertThat(room.addAmenity(Amenity.WHITEBOARD)).as("duplicate").isFalse();

        assertThat(room.getAmenities()).containsExactly(Amenity.WHITEBOARD, Amenity.MONITOR);
        assertThat(room.hasAmenity(Amenity.MONITOR)).isTrue();
        assertThatThrownBy(() -> room.getAmenities().add(Amenity.PROJECTOR))
                .isInstanceOf(UnsupportedOperationException.class);

        assertThat(room.removeAmenity(Amenity.MONITOR)).isTrue();
        assertThat(room.removeAmenity(Amenity.MONITOR)).isFalse();
        assertThat(room.getAmenities()).containsExactly(Amenity.WHITEBOARD);
    }

    @Test
    void canBeDeactivatedAndActivatedAgain() {
        Room room = new Room("G1", "Name", 1, RoomType.GROUP, EIGHT, TWENTY_TWO);

        room.deactivate();
        assertThat(room.isActive()).isFalse();

        room.activate();
        assertThat(room.isActive()).isTrue();
    }

    @Test
    void codeFloorAndTypeCanChange() {
        Room room = new Room("G1", "Name", 1, RoomType.GROUP, EIGHT, TWENTY_TWO);

        room.changeCode("  l3-q01 ");
        room.moveToFloor(3);
        room.changeType(RoomType.QUIET);

        assertThat(room.getCode()).as("normalized like a new room's code").isEqualTo("L3-Q01");
        assertThat(room.getFloor()).isEqualTo(3);
        assertThat(room.getType()).isEqualTo(RoomType.QUIET);
    }

    @Test
    void changesAreCheckedLikeTheConstructorsArguments() {
        Room room = new Room("G1", "Name", 1, RoomType.GROUP, EIGHT, TWENTY_TWO);

        assertThatIllegalArgumentException().isThrownBy(() -> room.changeCode(" ")).withMessageContaining("code");
        assertThatIllegalArgumentException().isThrownBy(() -> room.moveToFloor(Short.MAX_VALUE + 1));
        assertThatNullPointerException().isThrownBy(() -> room.changeType(null));
        assertThat(room.getCode()).isEqualTo("G1");
        assertThat(room.getFloor()).isEqualTo(1);
        assertThat(room.getType()).isEqualTo(RoomType.GROUP);
    }

    @Test
    void replacingTheAmenitiesAppliesOnlyTheDifferences() {
        Room room = new Room("G1", "Name", 1, RoomType.GROUP, EIGHT, TWENTY_TWO);
        room.addAmenity(Amenity.WHITEBOARD);
        room.addAmenity(Amenity.PROJECTOR);

        assertThat(room.replaceAmenities(Set.of(Amenity.PROJECTOR, Amenity.WHITEBOARD)))
                .as("the same set, in another order, is no change").isFalse();
        assertThat(room.replaceAmenities(List.of(Amenity.MONITOR, Amenity.PROJECTOR, Amenity.MONITOR))).isTrue();
        assertThat(room.getAmenities()).containsExactly(Amenity.PROJECTOR, Amenity.MONITOR);
        assertThat(room.replaceAmenities(Set.of())).isTrue();
        assertThat(room.getAmenities()).isEmpty();
        assertThat(room.replaceAmenities(Set.of())).isFalse();
    }

    @Test
    void replacingTheAmenitiesRejectsNullsAndKeepsTheOldSet() {
        Room room = new Room("G1", "Name", 1, RoomType.GROUP, EIGHT, TWENTY_TWO);
        room.addAmenity(Amenity.WHITEBOARD);

        assertThatNullPointerException().isThrownBy(() -> room.replaceAmenities(null));
        assertThatNullPointerException().isThrownBy(() -> room.replaceAmenities(Arrays.asList(Amenity.MONITOR, null)));
        assertThat(room.getAmenities()).containsExactly(Amenity.WHITEBOARD);
    }

    @Test
    void toStringShowsOnlySimpleColumns() {
        Room room = new Room("G1", "Group Room", 1, RoomType.GROUP, EIGHT, TWENTY_TWO);
        room.addAmenity(Amenity.PROJECTOR);

        assertThat(room.toString()).contains("G1", "GROUP").doesNotContain("PROJECTOR");
    }
}

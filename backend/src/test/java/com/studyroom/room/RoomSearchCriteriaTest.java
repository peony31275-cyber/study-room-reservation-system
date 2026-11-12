package com.studyroom.room;

import static com.studyroom.room.Amenity.MONITOR;
import static com.studyroom.room.Amenity.PROJECTOR;
import static com.studyroom.room.Amenity.WHITEBOARD;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Arrays;
import org.junit.jupiter.api.Test;

/** Search criteria as the controller builds them from request parameters. */
class RoomSearchCriteriaTest {

    @Test
    void amenitiesAreDistinctInDeclarationOrderAndWithoutNulls() {
        // A null stands for an empty "amenity=" parameter.
        RoomSearchCriteria criteria = RoomSearchCriteria.of(null, null, Arrays.asList(MONITOR, null, WHITEBOARD, MONITOR), null);

        assertThat(criteria.amenities()).containsExactly(WHITEBOARD, MONITOR);
    }

    @Test
    void noParametersMeanNoFilters() {
        assertThat(RoomSearchCriteria.of(null, null, null, null)).isEqualTo(RoomSearchCriteria.ANY);
        assertThat(RoomSearchCriteria.ANY.amenities()).isEmpty();
    }

    @Test
    void theAmenitiesCannotBeChangedAfterwards() {
        RoomSearchCriteria criteria = RoomSearchCriteria.of(null, null, Arrays.asList(WHITEBOARD), null);

        assertThatThrownBy(() -> criteria.amenities().add(PROJECTOR)).isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void floorsMustFitTheFloorColumn() {
        assertThat(RoomSearchCriteria.of(32767, null, null, null).floor()).isEqualTo(32767);
        assertThat(RoomSearchCriteria.of(-32768, null, null, null).floor()).isEqualTo(-32768);
        assertThatThrownBy(() -> RoomSearchCriteria.of(32768, null, null, null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> RoomSearchCriteria.of(-32769, null, null, null)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void theMinimumSeatCountCannotBeNegative() {
        assertThat(RoomSearchCriteria.of(null, null, null, 0).minSeats()).isZero();
        assertThatThrownBy(() -> RoomSearchCriteria.of(null, null, null, -1)).isInstanceOf(IllegalArgumentException.class);
    }
}

package com.studyroom.room;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Arrays;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.data.domain.Sort;

/**
 * The sort allow-list: exactly four fields and two directions are accepted, the pattern that the
 * controller validates with and the parser agree, and every order ends with id as the tie-breaker.
 */
class RoomSortTest {

    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '|', value = {
            "name|NAME|ASC", "name,asc|NAME|ASC", "name,desc|NAME|DESC",
            "code|CODE|ASC", "code,asc|CODE|ASC", "code,desc|CODE|DESC",
            "floor|FLOOR|ASC", "floor,asc|FLOOR|ASC", "floor,desc|FLOOR|DESC",
            "type|TYPE|ASC", "type,asc|TYPE|ASC", "type,desc|TYPE|DESC"})
    void everyAllowListedValueMatchesThePatternAndParses(String value, RoomSort.Field field, Sort.Direction direction) {
        assertThat(value).matches(RoomSort.PATTERN);
        assertThat(RoomSort.parse(value)).isEqualTo(new RoomSort(field, direction));
    }

    @ParameterizedTest(name = "\"{0}\"")
    @ValueSource(strings = {"", "price", "id", "createdAt", "roomType", "room_type", "NAME", "Name", "name,DESC",
            "name,Asc", "name,", ",asc", "name,asc,floor", "floor,desc,", "name desc", "name,ascending", " name", "name ",
            "name;DROP TABLE room", "name) desc, (select 1"})
    void anythingElseIsRejectedByThePatternAndTheParser(String value) {
        assertThat(value).doesNotMatch(RoomSort.PATTERN);
        assertThatThrownBy(() -> RoomSort.parse(value)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void theAllowListIsExactlyTheseFourFields() {
        assertThat(Arrays.stream(RoomSort.Field.values()).map(RoomSort.Field::parameter))
                .containsExactly("name", "code", "floor", "type");
    }

    @Test
    void theDefaultIsCodeAscending() {
        assertThat(RoomSort.DEFAULT).matches(RoomSort.PATTERN);
        assertThat(RoomSort.parse(RoomSort.DEFAULT)).isEqualTo(new RoomSort(RoomSort.Field.CODE, Sort.Direction.ASC));
    }

    @Test
    void tiesAreBrokenByIdAscendingWhateverTheDirection() {
        assertThat(RoomSort.parse("floor,desc").toSort().toList())
                .containsExactly(Sort.Order.desc("floor"), Sort.Order.asc("id"));
        assertThat(RoomSort.parse("name").toSort().toList())
                .containsExactly(Sort.Order.asc("name"), Sort.Order.asc("id"));
    }

    @ParameterizedTest
    @EnumSource(RoomSort.Field.class)
    void everyFieldSortsByAnAttributeOfTheRoomEntity(RoomSort.Field field) {
        for (Sort.Order order : new RoomSort(field, Sort.Direction.ASC).toSort()) {
            assertThat(Room.class).hasDeclaredFields(order.getProperty());
        }
    }
}

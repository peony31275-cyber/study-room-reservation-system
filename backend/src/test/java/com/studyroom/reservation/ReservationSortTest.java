package com.studyroom.reservation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.data.domain.Sort;

/** The allow-listed sort of reservation lists: what's accepted, and the order it produces. */
class ReservationSortTest {

    @Test
    void aFieldSortsAscendingUnlessADirectionIsGivenAndTiesFollowTheSameDirection() {
        assertThat(ReservationSort.parse("startTime").toSort())
                .isEqualTo(Sort.by(Sort.Direction.ASC, "startTime").and(Sort.by(Sort.Direction.ASC, "id")));
        assertThat(ReservationSort.parse("startTime,desc").toSort())
                .isEqualTo(Sort.by(Sort.Direction.DESC, "startTime").and(Sort.by(Sort.Direction.DESC, "id")));
        assertThat(ReservationSort.parse("createdAt,asc").toSort())
                .isEqualTo(Sort.by(Sort.Direction.ASC, "createdAt").and(Sort.by(Sort.Direction.ASC, "id")));
    }

    @Test
    void theDefaultIsNewestStartFirst() {
        assertThat(ReservationSort.parse(ReservationSort.DEFAULT))
                .isEqualTo(new ReservationSort(ReservationSort.Field.START_TIME, Sort.Direction.DESC));
    }

    @ParameterizedTest
    @ValueSource(strings = {"startTime", "startTime,asc", "startTime,desc", "createdAt", "createdAt,desc"})
    void theControllersPatternAcceptsTheAllowedValues(String value) {
        assertThat(Pattern.matches(ReservationSort.PATTERN, value)).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {"userId", "id", "status", "starttime", "startTime,", "startTime,up", "startTime;drop table",
            "seat.label"})
    void everythingElseIsRefusedByThePatternAndByTheParser(String value) {
        assertThat(Pattern.matches(ReservationSort.PATTERN, value)).isFalse();
        assertThatThrownBy(() -> ReservationSort.parse(value)).isInstanceOf(IllegalArgumentException.class);
    }
}

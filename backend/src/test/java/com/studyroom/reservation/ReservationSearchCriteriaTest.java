package com.studyroom.reservation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import com.studyroom.common.error.BusinessRuleViolationException;
import com.studyroom.common.error.ErrorCode;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** Reservation list filters as request parameters arrive: optional, repeated, out of order. */
class ReservationSearchCriteriaTest {

    @Test
    void missingFiltersMeanNoFilter() {
        ReservationSearchCriteria criteria = ReservationSearchCriteria.of(null, null, null, null, null, null);

        assertThat(criteria).isEqualTo(new ReservationSearchCriteria(null, null, null, Set.of(), null, null));
    }

    @Test
    void repeatedAndEmptyStatusesCollapse() {
        // An empty status parameter converts to null.
        ReservationSearchCriteria criteria = ReservationSearchCriteria.of(null, null, null,
                Arrays.asList(ReservationStatus.CONFIRMED, null, ReservationStatus.CONFIRMED, ReservationStatus.CHECKED_IN),
                null, null);

        assertThat(criteria.statuses()).containsExactlyInAnyOrder(ReservationStatus.CONFIRMED, ReservationStatus.CHECKED_IN);
    }

    @Test
    void timesWithAnyOffsetBecomeInstants() {
        ReservationSearchCriteria criteria = ReservationSearchCriteria.of(null, null, null, List.of(),
                OffsetDateTime.parse("2026-11-20T10:00:00-08:00"), OffsetDateTime.parse("2026-11-21T00:00:00+05:30"));

        assertThat(criteria.from()).isEqualTo(Instant.parse("2026-11-20T18:00:00Z"));
        assertThat(criteria.to()).isEqualTo(Instant.parse("2026-11-20T18:30:00Z"));
    }

    @Test
    void aWindowMustEndAfterItStarts() {
        OffsetDateTime from = OffsetDateTime.parse("2026-11-20T10:00:00-08:00");

        BusinessRuleViolationException refused = catchThrowableOfType(BusinessRuleViolationException.class,
                () -> ReservationSearchCriteria.of(null, null, null, null, from, from.withOffsetSameInstant(ZoneOffset.UTC)));

        assertThat(refused.getErrorCode()).isEqualTo(ErrorCode.INVALID_TIME_RANGE);
        assertThat(refused.getDetail()).isEqualTo("'to' must be after 'from'.");
    }

    @Test
    void aStudentsOwnListAlwaysNamesTheCallerWhateverTheCriteriaSaid() {
        ReservationSearchCriteria someoneElse = ReservationSearchCriteria.of(99L, 3L, null, List.of(), null, null);

        assertThat(someoneElse.ownedBy(7)).isEqualTo(new ReservationSearchCriteria(7L, 3L, null, Set.of(), null, null));
    }
}

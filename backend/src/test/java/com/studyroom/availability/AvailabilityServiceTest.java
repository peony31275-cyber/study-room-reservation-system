package com.studyroom.availability;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.studyroom.common.error.BusinessRuleViolationException;
import com.studyroom.common.error.ErrorCode;
import com.studyroom.reservation.BookingPolicy;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalTime;
import java.time.Period;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;

/**
 * Where the booking rules are checked, with the cache and the query mocked: the interval's rules
 * before the cache is asked, so an interval that has passed never reaches it; the opening hours on
 * every answer, the cache's included; and with caching off, only the query, exactly as before.
 */
class AvailabilityServiceTest {

    private static final ZoneId ZONE = ZoneId.of("America/Los_Angeles");
    /** 10:00 in the library, on Thursday 19 November 2026. */
    private static final Instant NOW = Instant.parse("2026-11-19T18:00:00Z");
    private static final Instant TOMORROW_TEN = Instant.parse("2026-11-20T18:00:00Z");
    private static final Instant TOMORROW_NOON = Instant.parse("2026-11-20T20:00:00Z");

    private final BookingPolicy policy = new BookingPolicy(ZONE, Duration.ofMinutes(30), Duration.ofHours(4),
            Period.ofDays(7), 3, Duration.ofMinutes(15), new BookingPolicy.CheckIn(Duration.ofMinutes(15),
                    Duration.ofMinutes(15)), Duration.ofSeconds(2), new BookingPolicy.Retry(3, Duration.ofMillis(50),
                    Duration.ofMillis(500)));
    private final Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);
    private final AvailabilityQuery query = mock(AvailabilityQuery.class);
    private final AvailabilityCache cache = mock(AvailabilityCache.class);

    @Test
    void cachingOffTheQueryAnswersEveryRequest() {
        Availability answer = availability(LocalTime.of(8, 0), LocalTime.of(22, 0));
        when(query.find(7, TOMORROW_TEN, TOMORROW_NOON)).thenReturn(answer);
        AvailabilityService service = new AvailabilityService(query, provider(null), policy, clock);

        assertThat(service.findAvailableSeats(7, TOMORROW_TEN, TOMORROW_NOON)).isEqualTo(answer.response());
        assertThat(service.isCaching()).isFalse();
    }

    @Test
    void cachingOnTheCacheIsAskedWithTheQueryForExactlyThisRoomAndInterval() {
        Availability answer = availability(LocalTime.of(8, 0), LocalTime.of(22, 0));
        when(cache.find(eq(7L), eq(TOMORROW_TEN), eq(TOMORROW_NOON), any())).thenReturn(answer);
        when(query.find(7, TOMORROW_TEN, TOMORROW_NOON)).thenReturn(answer);
        AvailabilityService service = new AvailabilityService(query, provider(cache), policy, clock);

        assertThat(service.findAvailableSeats(7, TOMORROW_TEN, TOMORROW_NOON)).isEqualTo(answer.response());

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Supplier<Availability>> database = ArgumentCaptor.forClass(Supplier.class);
        verify(cache).find(eq(7L), eq(TOMORROW_TEN), eq(TOMORROW_NOON), database.capture());
        verifyNoInteractions(query);
        assertThat(database.getValue().get()).as("what a miss runs").isSameAs(answer);
        verify(query).find(7, TOMORROW_TEN, TOMORROW_NOON);
    }

    @Test
    void cachingOnAnIntervalThatBreaksARuleNeverReachesTheCache() {
        AvailabilityService service = new AvailabilityService(query, provider(cache), policy, clock);

        assertThatThrownBy(() -> service.findAvailableSeats(7, NOW.minus(Duration.ofHours(2)), NOW.minus(Duration.ofHours(1))))
                .isInstanceOfSatisfying(BusinessRuleViolationException.class,
                        failure -> assertThat(failure.getErrorCode()).isEqualTo(ErrorCode.START_TIME_IN_PAST));
        assertThatThrownBy(() -> service.findAvailableSeats(7, TOMORROW_TEN.plusSeconds(60), TOMORROW_NOON))
                .isInstanceOfSatisfying(BusinessRuleViolationException.class,
                        failure -> assertThat(failure.getErrorCode()).isEqualTo(ErrorCode.INVALID_TIME_RANGE));
        verifyNoInteractions(cache, query);
    }

    @Test
    void cachingOnAnAnswerFromTheCacheIsCheckedAgainstItsOpeningHoursAsAFreshOneIs() {
        when(cache.find(eq(7L), eq(TOMORROW_TEN), eq(TOMORROW_NOON), any()))
                .thenReturn(availability(LocalTime.of(11, 0), LocalTime.of(22, 0)));
        AvailabilityService service = new AvailabilityService(query, provider(cache), policy, clock);

        assertThatThrownBy(() -> service.findAvailableSeats(7, TOMORROW_TEN, TOMORROW_NOON))
                .isInstanceOfSatisfying(BusinessRuleViolationException.class,
                        failure -> assertThat(failure.getErrorCode()).isEqualTo(ErrorCode.OUTSIDE_OPENING_HOURS));
    }

    private static Availability availability(LocalTime opensAt, LocalTime closesAt) {
        return new Availability(new RoomAvailabilityResponse(7, "Q07", "Quiet Room 7", TOMORROW_TEN, TOMORROW_NOON, 2,
                List.of(new AvailableSeatResponse(70, "A1", true, false))), opensAt, closesAt);
    }

    @SuppressWarnings("unchecked")
    private static ObjectProvider<AvailabilityCache> provider(AvailabilityCache cache) {
        ObjectProvider<AvailabilityCache> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(cache);
        return provider;
    }
}

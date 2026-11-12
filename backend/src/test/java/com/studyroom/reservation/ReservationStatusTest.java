package com.studyroom.reservation;

import static com.studyroom.reservation.ReservationStatus.CANCELLED;
import static com.studyroom.reservation.ReservationStatus.CHECKED_IN;
import static com.studyroom.reservation.ReservationStatus.COMPLETED;
import static com.studyroom.reservation.ReservationStatus.CONFIRMED;
import static com.studyroom.reservation.ReservationStatus.NO_SHOW;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * The lifecycle as the Java code knows it. {@code ReservationTableIT} checks that the database's
 * trigger allows exactly the same changes, pair by pair.
 */
class ReservationStatusTest {

    /** The names are stored data, and the database's CHECK constraint lists exactly these. */
    @Test
    void theStatusesAndTheirStoredNamesAreStable() {
        assertThat(Arrays.stream(ReservationStatus.values()).map(Enum::name))
                .containsExactly("CONFIRMED", "CHECKED_IN", "COMPLETED", "CANCELLED", "NO_SHOW");
    }

    @ParameterizedTest
    @CsvSource({
            "CONFIRMED,  true",
            "CHECKED_IN, true",
            "COMPLETED,  false",
            "CANCELLED,  false",
            "NO_SHOW,    false"})
    void onlyConfirmedAndCheckedInReservationsAreActive(ReservationStatus status, boolean active) {
        assertThat(status.isActive()).isEqualTo(active);
        assertThat(ReservationStatus.ACTIVE.contains(status)).isEqualTo(active);
    }

    @Test
    void theActiveSetCannotBeChanged() {
        assertThatThrownBy(() -> ReservationStatus.ACTIVE.add(CANCELLED)).isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void theLifecycleAllowsExactlyFourChanges() {
        List<String> allowed = new ArrayList<>();
        for (ReservationStatus from : ReservationStatus.values()) {
            for (ReservationStatus to : ReservationStatus.values()) {
                if (from.canChangeTo(to)) {
                    allowed.add(from + " -> " + to);
                }
            }
        }

        assertThat(allowed).containsExactlyInAnyOrder(
                "CONFIRMED -> CHECKED_IN",
                "CHECKED_IN -> COMPLETED",
                "CONFIRMED -> CANCELLED",
                "CONFIRMED -> NO_SHOW");
    }

    @ParameterizedTest
    @EnumSource(ReservationStatus.class)
    void noStatusChangesToItself(ReservationStatus status) {
        assertThat(status.canChangeTo(status)).isFalse();
    }

    @ParameterizedTest
    @EnumSource(value = ReservationStatus.class, names = {"COMPLETED", "CANCELLED", "NO_SHOW"})
    void everyInactiveStatusIsFinal(ReservationStatus status) {
        assertThat(ReservationStatus.values()).noneMatch(status::canChangeTo);
    }

    @Test
    void aCheckedInReservationCanOnlyBeCompleted() {
        // Cancelling and no-show detection apply to reservations nobody has checked in to.
        assertThat(CHECKED_IN.canChangeTo(COMPLETED)).isTrue();
        assertThat(CHECKED_IN.canChangeTo(CANCELLED)).isFalse();
        assertThat(CHECKED_IN.canChangeTo(NO_SHOW)).isFalse();
        assertThat(CHECKED_IN.canChangeTo(CONFIRMED)).isFalse();
    }

    @Test
    void aConfirmedReservationCanNeverBeCompletedWithoutACheckIn() {
        assertThat(CONFIRMED.canChangeTo(COMPLETED)).isFalse();
    }

    @Test
    void everyStatusIsReachableFromConfirmed() {
        List<ReservationStatus> reachable = new ArrayList<>(List.of(CONFIRMED));
        for (int i = 0; i < reachable.size(); i++) {
            for (ReservationStatus next : ReservationStatus.values()) {
                if (reachable.get(i).canChangeTo(next) && !reachable.contains(next)) {
                    reachable.add(next);
                }
            }
        }

        assertThat(reachable).containsExactlyInAnyOrder(ReservationStatus.values());
    }
}

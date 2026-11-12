package com.studyroom.reservation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;

import com.studyroom.room.Room;
import com.studyroom.room.RoomType;
import com.studyroom.room.Seat;
import com.studyroom.user.Role;
import com.studyroom.user.User;
import java.time.Instant;
import java.time.LocalTime;
import java.util.function.Consumer;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

/** The entity's own rules, without a database: construction, the lifecycle and what each change records. */
class ReservationTest {

    private static final Instant TEN = Instant.parse("2026-11-20T10:00:00Z");
    private static final Instant ELEVEN = Instant.parse("2026-11-20T11:00:00Z");

    // Never changed by the tests: a reservation only refers to them.
    private static final User STUDENT = new User("student@example.com", "hash", "A Student", Role.STUDENT);
    private static final User ADMIN = new User("admin@example.com", "hash", "An Admin", Role.ADMIN);
    private static final Seat SEAT = new Seat(
            new Room("L1-Q01", "Quiet Room", 1, RoomType.QUIET, LocalTime.of(8, 0), LocalTime.of(22, 0)), "A1", true, false);

    // ---- Construction ----

    @Test
    void aNewReservationIsConfirmedAndActive() {
        Reservation reservation = new Reservation(STUDENT, SEAT, TEN, ELEVEN);

        assertThat(reservation.getUser()).isSameAs(STUDENT);
        assertThat(reservation.getSeat()).isSameAs(SEAT);
        assertThat(reservation.getStartTime()).isEqualTo(TEN);
        assertThat(reservation.getEndTime()).isEqualTo(ELEVEN);
        assertThat(reservation.getStatus()).isEqualTo(ReservationStatus.CONFIRMED);
        assertThat(reservation.isActive()).isTrue();
        assertThat(reservation.getCheckedInAt()).isNull();
        assertThat(reservation.getCancelledAt()).isNull();
        assertThat(reservation.getCancelledBy()).isNull();
        assertThat(reservation.getCancelledById()).isNull();
        assertThat(reservation.getCancellationReason()).isNull();
        assertThat(reservation.getVersion()).isZero();
        assertThat(reservation.getId()).as("assigned by the database").isNull();
    }

    @Test
    void requiresAUserASeatAndBothTimes() {
        assertThatNullPointerException().isThrownBy(() -> new Reservation(null, SEAT, TEN, ELEVEN)).withMessageContaining("user");
        assertThatNullPointerException().isThrownBy(() -> new Reservation(STUDENT, null, TEN, ELEVEN)).withMessageContaining("seat");
        assertThatNullPointerException().isThrownBy(() -> new Reservation(STUDENT, SEAT, null, ELEVEN)).withMessageContaining("startTime");
        assertThatNullPointerException().isThrownBy(() -> new Reservation(STUDENT, SEAT, TEN, null)).withMessageContaining("endTime");
    }

    @ParameterizedTest
    @ValueSource(strings = {"2026-11-20T10:00:00Z", "2026-11-20T09:59:59.999999Z", "2026-11-20T09:00:00Z"})
    void theEndMustBeAfterTheStart(String end) {
        assertThatIllegalArgumentException()
                .isThrownBy(() -> new Reservation(STUDENT, SEAT, TEN, Instant.parse(end)))
                .withMessage("endTime must be after startTime");
    }

    @Test
    void theShortestReservationIsOneMicrosecond() {
        Reservation reservation = new Reservation(STUDENT, SEAT, TEN, TEN.plusNanos(1_000));

        assertThat(reservation.getEndTime()).isEqualTo("2026-11-20T10:00:00.000001Z");
    }

    @Test
    void timesMoreExactThanTheDatabaseStoresAreRefusedNotRounded() {
        // timestamptz keeps microseconds. Rounding a reservation's time silently would store a
        // different interval from the one requested.
        assertThatIllegalArgumentException()
                .isThrownBy(() -> new Reservation(STUDENT, SEAT, TEN.plusNanos(1), ELEVEN))
                .withMessageContaining("startTime must be a whole number of microseconds");
        assertThatIllegalArgumentException()
                .isThrownBy(() -> new Reservation(STUDENT, SEAT, TEN, ELEVEN.plusNanos(999)))
                .withMessageContaining("endTime must be a whole number of microseconds");
    }

    // ---- The lifecycle ----

    @Test
    void checkingInRecordsWhenAndKeepsTheReservationActive() {
        Reservation reservation = new Reservation(STUDENT, SEAT, TEN, ELEVEN);

        reservation.checkIn(Instant.parse("2026-11-20T09:58:30.123456789Z"));

        assertThat(reservation.getStatus()).isEqualTo(ReservationStatus.CHECKED_IN);
        assertThat(reservation.isActive()).isTrue();
        assertThat(reservation.getCheckedInAt())
                .as("truncated to microseconds, like the audit timestamps")
                .isEqualTo("2026-11-20T09:58:30.123456Z");
    }

    @Test
    void completingACheckedInReservationMakesItHistory() {
        Reservation reservation = new Reservation(STUDENT, SEAT, TEN, ELEVEN);
        reservation.checkIn(TEN);

        reservation.complete();

        assertThat(reservation.getStatus()).isEqualTo(ReservationStatus.COMPLETED);
        assertThat(reservation.isActive()).isFalse();
        assertThat(reservation.getCheckedInAt()).as("kept").isEqualTo(TEN);
    }

    @Test
    void cancellingRecordsWhoWhyAndWhen() {
        Reservation reservation = new Reservation(STUDENT, SEAT, TEN, ELEVEN);

        reservation.cancel(ADMIN, "  Room closed for cleaning  ", Instant.parse("2026-11-19T08:00:00.000000999Z"));

        assertThat(reservation.getStatus()).isEqualTo(ReservationStatus.CANCELLED);
        assertThat(reservation.isActive()).isFalse();
        assertThat(reservation.getCancelledBy()).isSameAs(ADMIN);
        assertThat(reservation.getCancellationReason()).isEqualTo("Room closed for cleaning");
        assertThat(reservation.getCancelledAt()).isEqualTo("2026-11-19T08:00:00Z");
        assertThat(reservation.getCheckedInAt()).isNull();
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "   ", "\t\n"})
    void aBlankCancellationReasonCountsAsNone(String reason) {
        Reservation reservation = new Reservation(STUDENT, SEAT, TEN, ELEVEN);

        reservation.cancel(STUDENT, reason, TEN);

        assertThat(reservation.getCancellationReason()).isNull();
    }

    @Test
    void theCancellationReasonIsOptional() {
        Reservation reservation = new Reservation(STUDENT, SEAT, TEN, ELEVEN);

        reservation.cancel(STUDENT, null, TEN);

        assertThat(reservation.getCancellationReason()).isNull();
        assertThat(reservation.getStatus()).isEqualTo(ReservationStatus.CANCELLED);
    }

    @Test
    void theCancellationReasonIsLimitedTo255CharactersAsTheColumnCountsThem() {
        // PostgreSQL's varchar(255) counts characters (code points), not UTF-16 units: 255 emoji
        // fit, though Java's length() says 510.
        String emoji = "📚";
        Reservation fits = new Reservation(STUDENT, SEAT, TEN, ELEVEN);
        fits.cancel(STUDENT, emoji.repeat(255), TEN);
        assertThat(fits.getCancellationReason()).hasSize(510);

        assertThatIllegalArgumentException()
                .isThrownBy(() -> new Reservation(STUDENT, SEAT, TEN, ELEVEN).cancel(STUDENT, "x".repeat(256), TEN))
                .withMessage("the cancellation reason must be at most 255 characters");
        assertThatIllegalArgumentException()
                .isThrownBy(() -> new Reservation(STUDENT, SEAT, TEN, ELEVEN).cancel(STUDENT, emoji.repeat(256), TEN));
    }

    @Test
    void cancellingNeedsSomeoneToCancelAndATime() {
        Reservation reservation = new Reservation(STUDENT, SEAT, TEN, ELEVEN);

        assertThatNullPointerException().isThrownBy(() -> reservation.cancel(null, "reason", TEN)).withMessageContaining("by");
        assertThatNullPointerException().isThrownBy(() -> reservation.cancel(STUDENT, "reason", null)).withMessageContaining("at");
        assertThatNullPointerException().isThrownBy(() -> reservation.checkIn(null)).withMessageContaining("at");
        assertThat(reservation.getStatus()).as("unchanged").isEqualTo(ReservationStatus.CONFIRMED);
    }

    @Test
    void aNoShowIsHistory() {
        Reservation reservation = new Reservation(STUDENT, SEAT, TEN, ELEVEN);

        reservation.markNoShow();

        assertThat(reservation.getStatus()).isEqualTo(ReservationStatus.NO_SHOW);
        assertThat(reservation.isActive()).isFalse();
        assertThat(reservation.getCheckedInAt()).isNull();
        assertThat(reservation.getCancelledAt()).isNull();
    }

    /** Every change the lifecycle doesn't allow, from every status, through the entity's own methods. */
    @ParameterizedTest(name = "{0}: {1}")
    @MethodSource("refusedChanges")
    void aChangeTheLifecycleDoesNotAllowIsRefusedAndChangesNothing(
            ReservationStatus from, String change, Consumer<Reservation> attempt) {
        Reservation reservation = inStatus(from);
        String before = snapshot(reservation);

        assertThatIllegalStateException()
                .isThrownBy(() -> attempt.accept(reservation))
                .withMessageContaining("is " + from + " and can't become");
        assertThat(snapshot(reservation)).isEqualTo(before);
    }

    static Stream<Arguments> refusedChanges() {
        Stream.Builder<Arguments> refused = Stream.builder();
        for (ReservationStatus from : ReservationStatus.values()) {
            if (!from.canChangeTo(ReservationStatus.CHECKED_IN)) {
                refused.add(Arguments.of(from, "check in", (Consumer<Reservation>) r -> r.checkIn(ELEVEN)));
            }
            if (!from.canChangeTo(ReservationStatus.COMPLETED)) {
                refused.add(Arguments.of(from, "complete", (Consumer<Reservation>) Reservation::complete));
            }
            if (!from.canChangeTo(ReservationStatus.CANCELLED)) {
                refused.add(Arguments.of(from, "cancel", (Consumer<Reservation>) r -> r.cancel(ADMIN, "late", ELEVEN)));
            }
            if (!from.canChangeTo(ReservationStatus.NO_SHOW)) {
                refused.add(Arguments.of(from, "mark as a no-show", (Consumer<Reservation>) Reservation::markNoShow));
            }
        }
        return refused.build();
    }

    // ---- Logging ----

    @Test
    void toStringShowsIdsTheIntervalAndTheStatusButNeverTheReason() {
        Reservation reservation = new Reservation(STUDENT, SEAT, TEN, ELEVEN);
        reservation.cancel(STUDENT, "Feeling unwell, see note from Dr. Example", TEN);

        assertThat(reservation.toString())
                .isEqualTo("Reservation[id=null, userId=null, seatId=null, startTime=2026-11-20T10:00:00Z, "
                        + "endTime=2026-11-20T11:00:00Z, status=CANCELLED]")
                .doesNotContain("unwell")
                .doesNotContain("student@example.com");
    }

    // ---- Helpers ----

    /** A reservation brought to {@code status} the only way there is: through the lifecycle. */
    private static Reservation inStatus(ReservationStatus status) {
        Reservation reservation = new Reservation(STUDENT, SEAT, TEN, ELEVEN);
        switch (status) {
            case CONFIRMED -> { }
            case CHECKED_IN -> reservation.checkIn(TEN);
            case COMPLETED -> {
                reservation.checkIn(TEN);
                reservation.complete();
            }
            case CANCELLED -> reservation.cancel(STUDENT, "changed plans", TEN.minusSeconds(3600));
            case NO_SHOW -> reservation.markNoShow();
        }
        assertThat(reservation.getStatus()).isEqualTo(status);
        return reservation;
    }

    private static String snapshot(Reservation reservation) {
        return reservation.getStatus() + "|" + reservation.getCheckedInAt() + "|" + reservation.getCancelledAt()
                + "|" + reservation.getCancelledBy() + "|" + reservation.getCancellationReason();
    }
}

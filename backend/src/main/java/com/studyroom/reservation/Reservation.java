package com.studyroom.reservation;

import com.studyroom.common.persistence.AuditableEntity;
import com.studyroom.room.Seat;
import com.studyroom.user.User;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.FetchType;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Objects;

/**
 * A seat reservation, mapped to the {@code reservation} table: one user's claim on one seat for
 * the half-open interval [{@link #getStartTime() startTime}, {@link #getEndTime() endTime}).
 *
 * <ul>
 *   <li><strong>The database decides conflicts.</strong> Nothing here looks for overlapping
 *       reservations. The exclusion constraints reject an overlapping active reservation when it's
 *       written, whichever transaction writes it (see {@code docs/architecture.md}, section 7).</li>
 *   <li><strong>The user and the seat are fixed for life.</strong> Both are set in the constructor,
 *       loaded lazily, and never written by an update ({@code updatable = false}). The associations
 *       are unidirectional: {@code User} and {@code Seat} know nothing of reservations. The database
 *       rejects any attempt to change either one, too.</li>
 *   <li><strong>The status follows the lifecycle</strong> of {@link ReservationStatus}, through
 *       {@link #checkIn}, {@link #complete}, {@link #cancel} and {@link #markNoShow}. They guard the
 *       state machine and nothing else. When a change is allowed (the check-in window, who may
 *       cancel, how long before a no-show) is booking logic, which belongs to the service.</li>
 *   <li><strong>Nothing is deleted.</strong> Cancelled, completed and no-show reservations stay as
 *       history.</li>
 *   <li>Every update increments {@link #getVersion() version}, so a stale copy can't overwrite newer
 *       data: of a check-in and a cancellation of the same reservation, only one can win.</li>
 *   <li>Instants are whole microseconds, the precision of {@code timestamptz}, so what's held in
 *       memory equals what's stored.</li>
 * </ul>
 *
 * <p>API responses are built from DTOs, never from this entity.
 */
@Entity
@Table(name = "reservation")
public class Reservation extends AuditableEntity {

    /** The longest cancellation reason, in characters (Unicode code points), as the column holds. */
    public static final int MAX_CANCELLATION_REASON_LENGTH = 255;

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** Loaded lazily: most work with a reservation needs only its owner's id. */
    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "user_id", nullable = false, updatable = false)
    private User user;

    /** Loaded lazily: most work with a reservation needs only its seat's id. */
    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "seat_id", nullable = false, updatable = false)
    private Seat seat;

    @Column(name = "start_time", nullable = false)
    private Instant startTime;

    @Column(name = "end_time", nullable = false)
    private Instant endTime;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 16)
    private ReservationStatus status;

    @Column(name = "checked_in_at")
    private Instant checkedInAt;

    @Column(name = "cancelled_at")
    private Instant cancelledAt;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "cancelled_by")
    private User cancelledBy;

    @Column(name = "cancellation_reason", length = MAX_CANCELLATION_REASON_LENGTH)
    private String cancellationReason;

    @Version
    @Column(name = "version", nullable = false)
    private long version;

    /** For JPA only. */
    protected Reservation() {
    }

    /**
     * Creates a {@link ReservationStatus#CONFIRMED confirmed} reservation. Whether the seat is free
     * isn't checked here: PostgreSQL decides that when the reservation is saved.
     *
     * @param startTime the first instant of the interval, in whole microseconds
     * @param endTime   the instant the interval ends (excluded), in whole microseconds; after
     *                  {@code startTime}
     */
    public Reservation(User user, Seat seat, Instant startTime, Instant endTime) {
        this.user = Objects.requireNonNull(user, "user must not be null");
        this.seat = Objects.requireNonNull(seat, "seat must not be null");
        this.startTime = requireMicroseconds(startTime, "startTime");
        this.endTime = requireMicroseconds(endTime, "endTime");
        if (!endTime.isAfter(startTime)) {
            throw new IllegalArgumentException("endTime must be after startTime");
        }
        this.status = ReservationStatus.CONFIRMED;
    }

    public Long getId() {
        return id;
    }

    /** The reservation's owner. A lazy reference: reading anything but its id needs an open session. */
    public User getUser() {
        return user;
    }

    /** The owner's id, available without loading the account. */
    public Long getUserId() {
        return user.getId();
    }

    /** The reserved seat. A lazy reference: reading anything but its id needs an open session. */
    public Seat getSeat() {
        return seat;
    }

    /** The seat's id, available without loading the seat. */
    public Long getSeatId() {
        return seat.getId();
    }

    /** The first instant of the reserved interval. */
    public Instant getStartTime() {
        return startTime;
    }

    /** The end of the reserved interval: the first instant that's no longer reserved. */
    public Instant getEndTime() {
        return endTime;
    }

    public ReservationStatus getStatus() {
        return status;
    }

    /** Whether the reservation occupies its interval: {@code CONFIRMED} or {@code CHECKED_IN}. */
    public boolean isActive() {
        return status.isActive();
    }

    /** When its owner checked in; {@code null} unless {@code CHECKED_IN} or {@code COMPLETED}. */
    public Instant getCheckedInAt() {
        return checkedInAt;
    }

    /** When it was cancelled; {@code null} unless {@code CANCELLED}. */
    public Instant getCancelledAt() {
        return cancelledAt;
    }

    /** Who cancelled it, as a lazy reference; {@code null} unless {@code CANCELLED}. */
    public User getCancelledBy() {
        return cancelledBy;
    }

    /** The id of whoever cancelled it, available without loading the account; {@code null} unless cancelled. */
    public Long getCancelledById() {
        return cancelledBy == null ? null : cancelledBy.getId();
    }

    /** The reason given when it was cancelled; {@code null} if none was given or it isn't cancelled. */
    public String getCancellationReason() {
        return cancellationReason;
    }

    public long getVersion() {
        return version;
    }

    /**
     * {@code CONFIRMED} → {@code CHECKED_IN}. The reservation goes on blocking its interval.
     *
     * @param at when the owner checked in, usually the clock's current instant; truncated to
     *           microseconds, like the audit timestamps
     * @throws IllegalStateException if the reservation isn't {@code CONFIRMED}
     */
    public void checkIn(Instant at) {
        Instant checkedIn = eventTime(at);
        changeStatus(ReservationStatus.CHECKED_IN);
        this.checkedInAt = checkedIn;
    }

    /**
     * {@code CHECKED_IN} → {@code COMPLETED}: the reservation is history, and blocks nothing.
     *
     * @throws IllegalStateException if the reservation isn't {@code CHECKED_IN}
     */
    public void complete() {
        changeStatus(ReservationStatus.COMPLETED);
    }

    /**
     * {@code CONFIRMED} → {@code CANCELLED}: the interval is free again at once.
     *
     * @param by     who cancels: the owner or an administrator
     * @param reason optional; surrounding whitespace is removed, and blank text counts as none. At
     *               most {@value #MAX_CANCELLATION_REASON_LENGTH} characters.
     * @param at     when it was cancelled, usually the clock's current instant; truncated to
     *               microseconds, like the audit timestamps
     * @throws IllegalStateException if the reservation isn't {@code CONFIRMED}
     */
    public void cancel(User by, String reason, Instant at) {
        Objects.requireNonNull(by, "by must not be null");
        String normalizedReason = normalizeReason(reason);
        Instant cancelled = eventTime(at);
        changeStatus(ReservationStatus.CANCELLED);
        this.cancelledBy = by;
        this.cancellationReason = normalizedReason;
        this.cancelledAt = cancelled;
    }

    /**
     * {@code CONFIRMED} → {@code NO_SHOW}: what's left of the interval is free again at once.
     *
     * @throws IllegalStateException if the reservation isn't {@code CONFIRMED}
     */
    public void markNoShow() {
        changeStatus(ReservationStatus.NO_SHOW);
    }

    /** Ids and the interval only: never the cancellation reason, which is free text. */
    @Override
    public String toString() {
        return "Reservation[id=" + id + ", userId=" + getUserId() + ", seatId=" + getSeatId()
                + ", startTime=" + startTime + ", endTime=" + endTime + ", status=" + status + "]";
    }

    /** Arguments are checked before this runs, so a refused call leaves the reservation unchanged. */
    private void changeStatus(ReservationStatus next) {
        if (!status.canChangeTo(next)) {
            throw new IllegalStateException("Reservation " + id + " is " + status + " and can't become " + next);
        }
        this.status = next;
    }

    private static Instant requireMicroseconds(Instant instant, String name) {
        Objects.requireNonNull(instant, name + " must not be null");
        if (instant.getNano() % 1_000 != 0) {
            throw new IllegalArgumentException(name + " must be a whole number of microseconds, the precision of timestamptz");
        }
        return instant;
    }

    private static Instant eventTime(Instant at) {
        return Objects.requireNonNull(at, "at must not be null").truncatedTo(ChronoUnit.MICROS);
    }

    private static String normalizeReason(String reason) {
        if (reason == null || reason.isBlank()) {
            return null;
        }
        String stripped = reason.strip();
        if (stripped.codePointCount(0, stripped.length()) > MAX_CANCELLATION_REASON_LENGTH) {
            throw new IllegalArgumentException(
                    "the cancellation reason must be at most " + MAX_CANCELLATION_REASON_LENGTH + " characters");
        }
        return stripped;
    }
}

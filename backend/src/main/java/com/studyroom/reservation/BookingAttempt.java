package com.studyroom.reservation;

import com.studyroom.common.error.ErrorCode;
import com.studyroom.common.error.ResourceConflictException;
import com.studyroom.common.error.ResourceNotFoundException;
import com.studyroom.room.BookableSeat;
import com.studyroom.room.BookableSeats;
import com.studyroom.room.Seat;
import com.studyroom.security.AccountNoLongerActiveException;
import com.studyroom.user.AccountStatus;
import com.studyroom.user.User;
import com.studyroom.user.UserService;
import jakarta.persistence.EntityManager;
import java.time.Clock;
import java.time.Instant;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * One attempt at a booking, in one transaction: lock, check, insert. {@link BookingService} runs
 * it, and runs it again in a new transaction if PostgreSQL aborts it for a transient reason.
 *
 * <p>The transaction runs at PostgreSQL's default isolation level, READ COMMITTED, on which the lock
 * order below relies: every statement sees what was committed before it began, so a query that
 * follows a lock sees everything committed by the transactions that held the lock before.
 */
@Service
class BookingAttempt {

    private static final Logger log = LoggerFactory.getLogger(BookingAttempt.class);

    private final UserService users;
    private final BookableSeats seats;
    private final ReservationRepository reservations;
    private final BookingPolicy policy;
    private final Clock clock;
    private final EntityManager entityManager;
    private final ApplicationEventPublisher events;

    BookingAttempt(UserService users, BookableSeats seats, ReservationRepository reservations, BookingPolicy policy,
            Clock clock, EntityManager entityManager, ApplicationEventPublisher events) {
        this.users = users;
        this.seats = seats;
        this.reservations = reservations;
        this.policy = policy;
        this.clock = clock;
        this.entityManager = entityManager;
        this.events = events;
    }

    /**
     * Books the seat for the user, or throws without leaving a trace. In this order
     * (docs/architecture.md, section 7.3):
     *
     * <ol>
     *   <li><strong>The rules that need no data</strong>, before any lock is taken: order, slot grid,
     *       duration, not in the past, within the horizon. One "now" from the clock serves the whole
     *       attempt.</li>
     *   <li><strong>The user's {@code app_user} row, {@code FOR NO KEY UPDATE}, and a bound on every
     *       lock wait from here on.</strong> Bookings by the same user queue here, so the quota is
     *       counted after the previous one has committed. The account is read again under the lock: if
     *       it was disabled or deleted since the request was authenticated, the booking is refused
     *       (401). The same statement sets the transaction's {@code lock_timeout}
     *       ({@code studyroom.booking.lock-timeout}) before it waits for the row
     *       ({@link UserService#lockAccount(long, java.time.Duration)}). A wait for this lock, or any
     *       below, that lasts longer fails with SQLSTATE {@code 55P03}, which isn't retried: the
     *       request gets 503, and the pooled connection it held goes back to the pool. Without it, a
     *       lock held for long (by a stalled transaction, or someone's open {@code psql} session) would
     *       hold one connection per waiting booking, until none was left for any request. It's
     *       {@code SET LOCAL}, so it ends with the transaction and never affects another one on the
     *       same connection; and it costs no round trip of its own.</li>
     *   <li><strong>The room, {@code FOR SHARE}, then the seat, {@code FOR NO KEY UPDATE}</strong>
     *       ({@link BookableSeats#lockForBooking}). Each read with its lock, so a deactivation that
     *       committed first is seen, and one that comes later waits for this transaction. Bookings of
     *       the same seat queue on the seat's lock.</li>
     *   <li><strong>The rules that need data,</strong> read under those locks: the room's opening
     *       hours, then the user's quota.</li>
     *   <li><strong>The insert, flushed.</strong> The exclusion constraints decide, here, whether the
     *       seat and the user are free: an overlap fails with SQLSTATE {@code 23P01}, answered with
     *       409 {@code SEAT_ALREADY_RESERVED} or {@code OVERLAPPING_RESERVATION}. Nothing in Java
     *       checks for overlaps first, and nothing asks the availability cache. Thanks to the locks, a
     *       conflicting booking that came first has committed by now, so the constraint refuses at
     *       once instead of waiting.</li>
     *   <li><strong>The announcement</strong>, {@link SeatOccupancyChanged}, which listeners act on only
     *       once the transaction has committed: the availability cache invalidates the room then. A
     *       booking that fails, or rolls back, announces nothing.</li>
     * </ol>
     *
     * <p>Every lock is the same kind for every booking and taken in the same order: user, room, seat.
     * So bookings never deadlock each other over them. A deadlock is still possible with a writer
     * that doesn't follow this order (raw SQL, for example); PostgreSQL then aborts one transaction,
     * and if it's this one, {@link BookingService} retries it.
     *
     * @param start whole instants on the slot grid, checked here
     */
    @Transactional
    public ReservationResponse book(long userId, long seatId, Instant start, Instant end) {
        Instant now = clock.instant();
        policy.checkInterval(start, end, now);

        Optional<AccountStatus> locked = policy.boundsLockWaits()
                ? users.lockAccount(userId, policy.lockTimeout())
                : users.lockAccount(userId);
        AccountStatus account = locked.orElseThrow(() -> accountGone(userId));
        if (!account.enabled()) {
            throw accountGone(userId);
        }
        BookableSeat seat = seats.lockForBooking(seatId).orElseThrow(() -> ResourceNotFoundException.of("Seat", seatId));

        policy.checkOpeningHours(start, end, seat.opensAt(), seat.closesAt());
        long notEnded = reservations.countNotEndedOfUser(userId, now);
        if (notEnded >= policy.maxActiveReservations()) {
            throw new ResourceConflictException(ErrorCode.RESERVATION_LIMIT_REACHED, "You already have " + notEnded
                    + " upcoming reservations, the most allowed at a time. Cancel one, or book again once one has ended.");
        }

        Reservation reservation = reservations.saveAndFlush(new Reservation(entityManager.getReference(User.class, userId),
                entityManager.getReference(Seat.class, seatId), start, end));
        events.publishEvent(SeatOccupancyChanged.inRoom(seat.roomId(), SeatOccupancyChanged.Cause.BOOKING));
        log.info("User {} reserved seat {} from {} to {} (reservation {})", userId, seatId, start, end, reservation.getId());
        return ReservationResponse.of(reservation, seat);
    }

    private static AccountNoLongerActiveException accountGone(long userId) {
        log.info("Booking refused: account {} was disabled or deleted after its request was authenticated", userId);
        return new AccountNoLongerActiveException(userId);
    }
}

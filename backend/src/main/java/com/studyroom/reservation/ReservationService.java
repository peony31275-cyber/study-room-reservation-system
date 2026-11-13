package com.studyroom.reservation;

import com.studyroom.common.error.ErrorCode;
import com.studyroom.common.error.ResourceConflictException;
import com.studyroom.common.error.ResourceNotFoundException;
import com.studyroom.security.CurrentUser;
import com.studyroom.user.User;
import jakarta.persistence.EntityManager;
import java.time.Clock;
import java.time.Instant;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * A user's own reservations: listing, reading, cancelling and checking in to them. Every query is
 * scoped to the caller in SQL ({@code user_id = ?}), so another user's reservation is never loaded
 * at all, and asking for one by id answers exactly like an id that doesn't exist (404).
 *
 * <p>Reads are one read-only transaction each, with a fixed number of queries: a page is one
 * query, plus its total unless the page shows it; a reservation is one query. The seat and the room
 * come with the reservation, never one query per row.
 */
@Service
@Transactional(readOnly = true)
class ReservationService {

    private static final Logger log = LoggerFactory.getLogger(ReservationService.class);

    private final ReservationRepository reservations;
    private final BookingPolicy policy;
    private final Clock clock;
    private final EntityManager entityManager;
    private final ApplicationEventPublisher events;

    ReservationService(ReservationRepository reservations, BookingPolicy policy, Clock clock, EntityManager entityManager,
            ApplicationEventPublisher events) {
        this.reservations = reservations;
        this.policy = policy;
        this.clock = clock;
        this.entityManager = entityManager;
        this.events = events;
    }

    /**
     * One page of the caller's reservations matching the filters, in the requested order.
     *
     * @param criteria the filters; whatever owner they name is replaced by the caller
     */
    public Page<ReservationResponse> listOwn(CurrentUser caller, ReservationSearchCriteria criteria, int page, int size,
            ReservationSort sort) {
        return reservations.findAll(ReservationSpecifications.matching(criteria.ownedBy(caller.id())),
                PageRequest.of(page, size, sort.toSort())).map(ReservationResponse::of);
    }

    /**
     * The caller's reservation with this id.
     *
     * @throws ResourceNotFoundException if the caller has no reservation with this id
     */
    public ReservationResponse getOwn(long id, CurrentUser caller) {
        return ReservationResponse.of(findOwn(id, caller));
    }

    /**
     * Cancels the caller's reservation: it becomes {@code CANCELLED}, with the time and the caller
     * recorded, and stays as history. Its interval is free at once.
     *
     * <ul>
     *   <li>Only a {@code CONFIRMED} reservation can be cancelled: not a checked-in one, and not one
     *       that's over. The trigger {@code reservation_status_transition_allowed} would refuse any
     *       other change anyway.</li>
     *   <li>Only before the cutoff: while now is before start minus
     *       {@code studyroom.booking.cancellation-cutoff}.</li>
     *   <li>A concurrent change of the same reservation (a second cancellation, or an administrator's)
     *       is caught by its version: the {@code UPDATE ... WHERE version = ?} of the one that comes
     *       second matches no row, and it gets 409 {@code OPTIMISTIC_LOCK_CONFLICT}. Exactly one
     *       cancellation is ever recorded.</li>
     *   <li>It announces {@link SeatOccupancyChanged}, acted on once the transaction has committed: the
     *       availability cache invalidates the room then.</li>
     * </ul>
     *
     * @throws ResourceNotFoundException if the caller has no reservation with this id
     * @throws ResourceConflictException {@code RESERVATION_NOT_CANCELLABLE} or
     *         {@code CANCELLATION_DEADLINE_PASSED}
     */
    @Transactional
    public ReservationResponse cancelOwn(long id, CurrentUser caller) {
        Reservation reservation = findOwn(id, caller);
        Instant now = clock.instant();
        if (reservation.getStatus() != ReservationStatus.CONFIRMED) {
            throw new ResourceConflictException(ErrorCode.RESERVATION_NOT_CANCELLABLE, "Reservation " + id + " is "
                    + reservation.getStatus() + ": only a confirmed reservation can be cancelled.");
        }
        Instant deadline = policy.cancellationDeadline(reservation.getStartTime());
        if (!now.isBefore(deadline)) {
            throw new ResourceConflictException(ErrorCode.CANCELLATION_DEADLINE_PASSED, "Reservation " + id
                    + " can no longer be cancelled: cancellations close " + BookingPolicy.describe(policy.cancellationCutoff())
                    + " before the start.");
        }
        reservation.cancel(entityManager.getReference(User.class, caller.id()), null, now);
        reservations.flush();
        events.publishEvent(SeatOccupancyChanged.inRoom(reservation.getSeat().getRoomId(),
                SeatOccupancyChanged.Cause.CANCELLATION));
        log.info("User {} cancelled their reservation {}", caller.id(), id);
        return ReservationResponse.of(reservation);
    }

    /**
     * Checks the caller in to their reservation: it becomes {@code CHECKED_IN}, with the time from the
     * application's clock, and goes on blocking its seat and its owner's time until it ends, when the
     * lifecycle job completes it. The owner, the seat and the interval stay as they were.
     *
     * <ul>
     *   <li>Only a {@code CONFIRMED} reservation: one already checked in, cancelled, completed or a
     *       no-show gets {@code INVALID_STATUS_TRANSITION}, so a repeated check-in changes nothing.
     *       The trigger {@code reservation_status_transition_allowed} would refuse any other change
     *       anyway.</li>
     *   <li>Only within the check-in window ({@link BookingPolicy#checkCheckInTime}), both instants
     *       included, and before the end.</li>
     *   <li>A concurrent change of the same reservation, such as the lifecycle job recording a
     *       no-show at the window's last instant, an administrator's cancellation, or a second
     *       check-in, is caught by its version: the {@code UPDATE ... WHERE version = ?} of the one
     *       that comes second matches no row, and it gets 409 {@code OPTIMISTIC_LOCK_CONFLICT}. Exactly
     *       one of them is ever recorded.</li>
     * </ul>
     *
     * <p>Logged at debug level only: a check-in is the normal course of a reservation, unlike a
     * cancellation. It announces nothing either: a checked-in reservation takes its seat exactly as
     * the confirmed one did, so what's free doesn't change.
     *
     * @throws ResourceNotFoundException if the caller has no reservation with this id
     * @throws ResourceConflictException {@code INVALID_STATUS_TRANSITION}, {@code CHECK_IN_TOO_EARLY} or
     *         {@code CHECK_IN_TOO_LATE}, in this order of precedence
     */
    @Transactional
    public ReservationResponse checkInOwn(long id, CurrentUser caller) {
        Reservation reservation = findOwn(id, caller);
        Instant now = clock.instant();
        if (reservation.getStatus() != ReservationStatus.CONFIRMED) {
            throw new ResourceConflictException(ErrorCode.INVALID_STATUS_TRANSITION, "Reservation " + id + " is "
                    + reservation.getStatus() + ": only a confirmed reservation can be checked in to.");
        }
        policy.checkCheckInTime(reservation.getStartTime(), reservation.getEndTime(), now);
        reservation.checkIn(now);
        reservations.flush();
        log.debug("User {} checked in to their reservation {}", caller.id(), id);
        return ReservationResponse.of(reservation);
    }

    private Reservation findOwn(long id, CurrentUser caller) {
        return reservations.findOwnedById(id, caller.id()).orElseThrow(() -> ResourceNotFoundException.of("Reservation", id));
    }
}

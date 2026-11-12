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
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * A user's own reservations: listing, reading and cancelling them. Every query is scoped to the
 * caller in SQL ({@code user_id = ?}), so another user's reservation is never loaded at all, and
 * asking for one by id answers exactly like an id that doesn't exist (404).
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

    ReservationService(ReservationRepository reservations, BookingPolicy policy, Clock clock, EntityManager entityManager) {
        this.reservations = reservations;
        this.policy = policy;
        this.clock = clock;
        this.entityManager = entityManager;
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
        log.info("User {} cancelled their reservation {}", caller.id(), id);
        return ReservationResponse.of(reservation);
    }

    private Reservation findOwn(long id, CurrentUser caller) {
        return reservations.findOwnedById(id, caller.id()).orElseThrow(() -> ResourceNotFoundException.of("Reservation", id));
    }
}

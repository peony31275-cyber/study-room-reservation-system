package com.studyroom.reservation;

import com.studyroom.common.error.ErrorCode;
import com.studyroom.common.error.ResourceConflictException;
import com.studyroom.common.error.ResourceNotFoundException;
import com.studyroom.security.CurrentUser;
import com.studyroom.user.User;
import com.studyroom.user.UserService;
import com.studyroom.user.UserSummary;
import jakarta.persistence.EntityManager;
import java.time.Clock;
import java.time.Instant;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Every user's reservations, for administrators: searching them, and cancelling one.
 *
 * <p><strong>Administrators only, twice.</strong> The URL rules restrict
 * {@code /api/v1/admin/**} to {@code ADMIN}, and {@code @PreAuthorize} checks again before any method
 * runs. Both read the caller's role from the database for this request, so a demoted administrator
 * is refused at once.
 *
 * <p>Owners are shown with their id, name and email, which the user module reads for a whole page
 * in one query ({@link UserService#findSummaries}), so no account entity, and no password hash,
 * is ever loaded here.
 */
@Service
@Transactional(readOnly = true)
@PreAuthorize("hasRole('ADMIN')")
class ReservationAdministrationService {

    private static final Logger log = LoggerFactory.getLogger(ReservationAdministrationService.class);

    private final ReservationRepository reservations;
    private final UserService users;
    private final Clock clock;
    private final EntityManager entityManager;
    private final ApplicationEventPublisher events;

    ReservationAdministrationService(ReservationRepository reservations, UserService users, Clock clock,
            EntityManager entityManager, ApplicationEventPublisher events) {
        this.reservations = reservations;
        this.users = users;
        this.clock = clock;
        this.entityManager = entityManager;
        this.events = events;
    }

    /**
     * One page of the reservations matching the filters, every user's, with their owners. Two
     * queries however many reservations the page holds: the page, with its seats and rooms, then the
     * page's owners; plus the total, unless the page shows it.
     */
    public Page<AdminReservationResponse> search(ReservationSearchCriteria criteria, int page, int size,
            ReservationSort sort) {
        Page<Reservation> found = reservations.findAll(ReservationSpecifications.matching(criteria),
                PageRequest.of(page, size, sort.toSort()));
        Set<Long> ownerIds = found.getContent().stream().map(Reservation::getUserId).collect(Collectors.toSet());
        Map<Long, UserSummary> owners = users.findSummaries(ownerIds);
        return found.map(reservation -> AdminReservationResponse.of(reservation, owners.get(reservation.getUserId())));
    }

    /**
     * Cancels any user's reservation: it becomes {@code CANCELLED}, with the time, the administrator
     * and the reason recorded, and stays as history. Its owner sees that an administrator cancelled
     * it, and the reason.
     *
     * <p>Permitted for a {@code CONFIRMED} reservation that hasn't ended, even after its owner's
     * cancellation cutoff, or after its start (a seat nobody checked in to can be freed). Not for one
     * that's checked in (the lifecycle ends it by completing it), over, or already cancelled. A
     * concurrent change is caught by the reservation's version, as for its owner's cancellation. It
     * announces {@link SeatOccupancyChanged}, acted on once the transaction has committed.
     *
     * @param reason optional; surrounding whitespace is removed, and blank text counts as none
     * @throws ResourceNotFoundException if no reservation has this id
     * @throws ResourceConflictException ({@code RESERVATION_NOT_CANCELLABLE}) if it isn't
     *         {@code CONFIRMED}, or has ended
     */
    @Transactional
    public AdminReservationResponse cancel(long id, String reason, CurrentUser admin) {
        Reservation reservation = reservations.findWithSeatAndRoomById(id)
                .orElseThrow(() -> ResourceNotFoundException.of("Reservation", id));
        Instant now = clock.instant();
        if (reservation.getStatus() != ReservationStatus.CONFIRMED) {
            throw new ResourceConflictException(ErrorCode.RESERVATION_NOT_CANCELLABLE, "Reservation " + id + " is "
                    + reservation.getStatus() + ": only a confirmed reservation can be cancelled.");
        }
        if (!reservation.getEndTime().isAfter(now)) {
            throw new ResourceConflictException(ErrorCode.RESERVATION_NOT_CANCELLABLE, "Reservation " + id
                    + " has already ended, so it's history and can't be cancelled.");
        }
        reservation.cancel(entityManager.getReference(User.class, admin.id()), reason, now);
        reservations.flush();
        events.publishEvent(SeatOccupancyChanged.inRoom(reservation.getSeat().getRoomId(),
                SeatOccupancyChanged.Cause.CANCELLATION));
        log.info("Admin {} cancelled reservation {} of user {}", admin.id(), id, reservation.getUserId());
        return AdminReservationResponse.of(reservation, users.findSummaries(Set.of(reservation.getUserId()))
                .get(reservation.getUserId()));
    }
}

package com.studyroom.reservation;

import java.time.Instant;
import java.util.List;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

/**
 * Spring Data JPA repository for {@link Reservation}. Lookup by id and saving come from
 * {@link JpaRepository}.
 *
 * <p><strong>None of these queries guarantees anything about conflicts.</strong> A query sees only
 * committed rows (and the calling transaction's own), so between a query finding a seat free and
 * an insert, another transaction can reserve it. The exclusion constraints decide when the row is
 * written. The overlap queries exist to show and explain conflicts, never to prevent them.
 *
 * <p><strong>Paged queries fix their own order.</strong> Pass an unsorted {@link Pageable}, such
 * as {@code PageRequest.of(page, size)}; a sort in it would be appended after the query's order.
 *
 * <p><strong>The overlap queries are native SQL,</strong> because JPQL can't express a range
 * overlap ({@code &&}). They repeat the exclusion constraints' expression,
 * {@code tstzrange(start_time, end_time, '[)')}, exactly, and name the active statuses as literals,
 * so that PostgreSQL can serve them from the constraints' partial GiST indexes. A different but
 * equivalent expression, or statuses passed as a parameter, can keep the index from being used.
 * {@code ReservationRepositoryIT} checks the plans.
 *
 * <p>Package-private on purpose. Other modules will go through the reservation module's services.
 */
interface ReservationRepository extends JpaRepository<Reservation, Long> {

    /** The SQL of {@link #findActiveOnSeatOverlapping}, served by the index of {@code reservation_seat_no_overlap}. */
    String ACTIVE_ON_SEAT_OVERLAPPING = """
            SELECT * FROM reservation
            WHERE seat_id = :seatId
              AND status IN ('CONFIRMED', 'CHECKED_IN')
              AND tstzrange(start_time, end_time, '[)') && tstzrange(:from, :to, '[)')
            ORDER BY start_time, id
            """;

    /** The SQL of {@link #findActiveOfUserOverlapping}, served by the index of {@code reservation_user_no_overlap}. */
    String ACTIVE_OF_USER_OVERLAPPING = """
            SELECT * FROM reservation
            WHERE user_id = :userId
              AND status IN ('CONFIRMED', 'CHECKED_IN')
              AND tstzrange(start_time, end_time, '[)') && tstzrange(:from, :to, '[)')
            ORDER BY start_time, id
            """;

    /**
     * A user's reservations of every status, newest first (latest start time, then highest id).
     * Served by {@code reservation_user_start_idx}.
     */
    @Query("select r from Reservation r where r.user.id = :userId order by r.startTime desc, r.id desc")
    Page<Reservation> findAllOfUser(long userId, Pageable page);

    /**
     * A user's reservation history, newest first: every reservation that's over, because it has
     * ended ({@code endTime <= now}) or because it's no longer active (completed, cancelled or a
     * no-show, even if its interval hasn't come yet). Upcoming and ongoing active reservations
     * aren't history. Served by {@code reservation_user_start_idx}.
     */
    @Query("""
            select r from Reservation r
            where r.user.id = :userId
              and (r.endTime <= :now
                   or r.status in (com.studyroom.reservation.ReservationStatus.COMPLETED,
                                   com.studyroom.reservation.ReservationStatus.CANCELLED,
                                   com.studyroom.reservation.ReservationStatus.NO_SHOW))
            order by r.startTime desc, r.id desc
            """)
    Page<Reservation> findHistoryOfUser(long userId, Instant now, Pageable page);

    /**
     * A seat's reservations of every status, newest first: its history and schedule. Served by
     * {@code reservation_seat_start_idx}.
     */
    @Query("select r from Reservation r where r.seat.id = :seatId order by r.startTime desc, r.id desc")
    Page<Reservation> findAllOfSeat(long seatId, Pageable page);

    /**
     * The reservations with this status, earliest start first. There's no index on the status
     * alone (see {@code V3__create_reservation.sql}): this reads the table.
     */
    @Query("select r from Reservation r where r.status = :status order by r.startTime, r.id")
    Page<Reservation> findAllWithStatus(ReservationStatus status, Pageable page);

    /**
     * The seat's active reservations that overlap the half-open interval [{@code from}, {@code to}),
     * in time order. One that ends at {@code from}, or starts at {@code to}, doesn't overlap.
     *
     * @param to after {@code from}
     */
    @Query(value = ACTIVE_ON_SEAT_OVERLAPPING, nativeQuery = true)
    List<Reservation> findActiveOnSeatOverlapping(long seatId, Instant from, Instant to);

    /**
     * The user's active reservations, on any seats, that overlap the half-open interval
     * [{@code from}, {@code to}), in time order.
     *
     * @param to after {@code from}
     */
    @Query(value = ACTIVE_OF_USER_OVERLAPPING, nativeQuery = true)
    List<Reservation> findActiveOfUserOverlapping(long userId, Instant from, Instant to);
}

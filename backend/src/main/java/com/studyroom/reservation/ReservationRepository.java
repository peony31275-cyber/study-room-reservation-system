package com.studyroom.reservation;

import java.time.Instant;
import java.time.LocalTime;
import java.util.List;
import java.util.Optional;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;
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
 * <p><strong>"Not ended" is an overlap with [now, ∞).</strong> The queries about reservations that
 * haven't ended compare {@code tstzrange(start_time, end_time, '[)') && tstzrange(:now, NULL, '[)')}
 * (a {@code NULL} upper bound is unbounded), which is {@code end_time > now} written so that the same
 * partial GiST indexes serve it: they hold active reservations only, however long the history grows.
 * A plain {@code end_time > :now} would have to be answered from the B-tree indexes, which hold every
 * status.
 *
 * <p>Filtered, sorted and paged lists come from {@link JpaSpecificationExecutor} with
 * {@link ReservationSpecifications}.
 *
 * <p>Package-private on purpose. Other modules go through the reservation module's services.
 */
interface ReservationRepository extends JpaRepository<Reservation, Long>, JpaSpecificationExecutor<Reservation> {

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

    /** The SQL of {@link #countNotEndedOfUser}, served by the index of {@code reservation_user_no_overlap}. */
    String NOT_ENDED_OF_USER = """
            SELECT count(*) FROM reservation
            WHERE user_id = :userId
              AND status IN ('CONFIRMED', 'CHECKED_IN')
              AND tstzrange(start_time, end_time, '[)') && tstzrange(:now, NULL, '[)')
            """;

    /** The SQL of {@link #existsNotEndedOnSeat}, served by the index of {@code reservation_seat_no_overlap}. */
    String NOT_ENDED_ON_SEAT = """
            SELECT EXISTS (
                SELECT 1 FROM reservation
                WHERE seat_id = :seatId
                  AND status IN ('CONFIRMED', 'CHECKED_IN')
                  AND tstzrange(start_time, end_time, '[)') && tstzrange(:now, NULL, '[)'))
            """;

    /**
     * The SQL of {@link #existsNotEndedInRoom}: the room's seats, then the seat index of
     * {@code reservation_seat_no_overlap} for each.
     */
    String NOT_ENDED_IN_ROOM = """
            SELECT EXISTS (
                SELECT 1 FROM reservation
                WHERE seat_id IN (SELECT id FROM seat WHERE room_id = :roomId)
                  AND status IN ('CONFIRMED', 'CHECKED_IN')
                  AND tstzrange(start_time, end_time, '[)') && tstzrange(:now, NULL, '[)'))
            """;

    /**
     * The SQL of {@link #countNotEndedInRoomOutsideHours}: the room's seats, then the seat index of
     * {@code reservation_seat_no_overlap} for each, then the opening-hours rule of
     * {@code BookingPolicy.checkOpeningHours} for each reservation found, in the library's local time:
     * start and end on one date, the start at or after the opening time, the end at or before the
     * closing time. {@code AT TIME ZONE} with the zone's name applies its daylight-saving rules, as
     * {@code java.time} does; only a reservation that fails the rule is counted.
     */
    String NOT_ENDED_IN_ROOM_OUTSIDE_HOURS = """
            SELECT count(*) FROM reservation
            WHERE seat_id IN (SELECT id FROM seat WHERE room_id = :roomId)
              AND status IN ('CONFIRMED', 'CHECKED_IN')
              AND tstzrange(start_time, end_time, '[)') && tstzrange(:now, NULL, '[)')
              AND NOT ((start_time AT TIME ZONE :zone)::date = (end_time AT TIME ZONE :zone)::date
                       AND (start_time AT TIME ZONE :zone)::time >= :opensAt
                       AND (end_time AT TIME ZONE :zone)::time <= :closesAt)
            """;

    /**
     * The SQL of {@link #findOccupiedSeatIdsOfRoom}: the room's seats, then the seat index of
     * {@code reservation_seat_no_overlap} for each.
     */
    String OCCUPIED_SEATS_OF_ROOM = """
            SELECT DISTINCT seat_id FROM reservation
            WHERE seat_id IN (SELECT id FROM seat WHERE room_id = :roomId)
              AND status IN ('CONFIRMED', 'CHECKED_IN')
              AND tstzrange(start_time, end_time, '[)') && tstzrange(:from, :to, '[)')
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

    /**
     * How many of the user's reservations are active and haven't ended (end after {@code now}): the
     * count the booking quota limits. Ended ones don't count, even before the lifecycle job has
     * settled them.
     */
    @Query(value = NOT_ENDED_OF_USER, nativeQuery = true)
    long countNotEndedOfUser(long userId, Instant now);

    /** Whether the seat has an active reservation that hasn't ended: one that blocks its retirement. */
    @Query(value = NOT_ENDED_ON_SEAT, nativeQuery = true)
    boolean existsNotEndedOnSeat(long seatId, Instant now);

    /** Whether any seat of the room has an active reservation that hasn't ended. */
    @Query(value = NOT_ENDED_IN_ROOM, nativeQuery = true)
    boolean existsNotEndedInRoom(long roomId, Instant now);

    /**
     * How many of the room's active reservations that haven't ended don't fit the opening hours
     * {@code opensAt} to {@code closesAt} of their local date in {@code zone}: those a change to these
     * hours would leave out.
     *
     * @param zone a time-zone name PostgreSQL knows, such as {@code America/Los_Angeles}
     */
    @Query(value = NOT_ENDED_IN_ROOM_OUTSIDE_HOURS, nativeQuery = true)
    long countNotEndedInRoomOutsideHours(long roomId, LocalTime opensAt, LocalTime closesAt, String zone, Instant now);

    /**
     * The ids of the room's seats that have an active reservation overlapping [{@code from},
     * {@code to}): only ids, however many reservations there are.
     */
    @Query(value = OCCUPIED_SEATS_OF_ROOM, nativeQuery = true)
    List<Long> findOccupiedSeatIdsOfRoom(long roomId, Instant from, Instant to);

    /**
     * The reservation with this id if it belongs to the user, with its seat and room: one query. A
     * reservation of another user is as absent as one that doesn't exist.
     */
    @Query("select r from Reservation r join fetch r.seat s join fetch s.room where r.id = :id and r.user.id = :userId")
    Optional<Reservation> findOwnedById(long id, long userId);

    /** The reservation with this id, with its seat and room: one query. */
    @Query("select r from Reservation r join fetch r.seat s join fetch s.room where r.id = :id")
    Optional<Reservation> findWithSeatAndRoomById(long id);
}

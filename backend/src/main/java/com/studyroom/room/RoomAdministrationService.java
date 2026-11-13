package com.studyroom.room;

import com.studyroom.common.error.ErrorCode;
import com.studyroom.common.error.ResourceConflictException;
import com.studyroom.common.error.ResourceNotFoundException;
import com.studyroom.security.CurrentUser;
import java.time.Clock;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Room and seat management for administrators: every room, active or not, and every seat, retired
 * or not. Nothing is ever deleted: rooms are deactivated and seats retired, so ids and history stay
 * intact.
 *
 * <p><strong>Administrators only, twice.</strong> The URL rules already restrict
 * {@code /api/v1/admin/**} to {@code ADMIN}, and {@code @PreAuthorize} checks again before any
 * method runs, so no other caller can reach this service.
 *
 * <p><strong>One transaction per operation.</strong> Every write is flushed before the method
 * returns. A rejected write (a duplicate code or label, a stale version) therefore surfaces inside
 * the transaction, which rolls back completely: a batch of seats is created entirely or not at all.
 * Responses are built after the flush, so they carry the new version.
 *
 * <p><strong>Optimistic locking, in two layers.</strong> Every update names the version it's based
 * on. A version that doesn't match the stored one is refused before anything changes (409
 * {@code OPTIMISTIC_LOCK_CONFLICT}). A concurrent update committed between that check and this
 * transaction's own write is caught by {@code @Version}: the {@code UPDATE ... WHERE version = ?}
 * matches no row, and the same 409 follows. No update can silently overwrite another.
 *
 * <p><strong>Reservations block deactivation.</strong> A room or seat with a confirmed or
 * checked-in reservation that hasn't ended can't be taken out of service: 409
 * {@code ROOM_HAS_ACTIVE_RESERVATIONS} or {@code SEAT_HAS_ACTIVE_RESERVATIONS}, and nothing changes.
 * Reservations are never cancelled to make room for a deactivation. A deactivation locks its row
 * first and only then asks {@link ActiveReservations}: a booking has to lock the same row before it
 * inserts, so the two can't both commit (docs/architecture.md, section 7.8).
 *
 * <p><strong>Reservations block opening hours that would leave them out</strong> in the same way: 409
 * {@code OPENING_HOURS_CONFLICT}, after the same lock (docs/architecture.md, section 7.10).
 *
 * <p><strong>Every change to an existing room or its seats is announced</strong> with
 * {@link RoomChanged}, inside its transaction, after its write: the availability cache invalidates
 * the room once the transaction has committed, and a change that's refused or rolled back announces
 * nothing. Even a request that turns out to change nothing announces it; invalidating once too often
 * costs a cache miss, while missing a change would show stale seats.
 */
@Service
@Transactional
@PreAuthorize("hasRole('ADMIN')")
class RoomAdministrationService {

    private static final Logger log = LoggerFactory.getLogger(RoomAdministrationService.class);

    /** How many already-taken labels a conflict message names before it summarizes the rest. */
    private static final int LABELS_NAMED = 10;
    private static final DateTimeFormatter HOURS = DateTimeFormatter.ofPattern("HH:mm", Locale.ROOT);

    private final RoomRepository rooms;
    private final SeatRepository seats;
    private final ActiveReservations reservations;
    private final Clock clock;
    private final ApplicationEventPublisher events;

    RoomAdministrationService(RoomRepository rooms, SeatRepository seats, ActiveReservations reservations, Clock clock,
            ApplicationEventPublisher events) {
        this.rooms = rooms;
        this.seats = seats;
        this.reservations = reservations;
        this.clock = clock;
        this.events = events;
    }

    // ---- Reading ----

    /**
     * One page of the rooms matching the criteria, whatever their status, unless {@code active}
     * selects one. A fixed number of queries, like the browsing search: the page, its total unless
     * the page shows it, then the amenities and seat counts of exactly that page's rooms.
     *
     * @param active only active rooms if {@code true}, only inactive ones if {@code false}, all if
     *               {@code null}
     */
    @Transactional(readOnly = true)
    public Page<AdminRoomSummaryResponse> search(RoomSearchCriteria criteria, Boolean active, int page, int size,
            RoomSort sort) {
        Page<Room> found = rooms.findAll(RoomSpecifications.matchingAnyStatus(criteria, active),
                PageRequest.of(page, size, sort.toSort()));
        List<Long> roomIds = found.getContent().stream().map(Room::getId).toList();
        // An empty page needs no further queries.
        Map<Long, Set<Amenity>> amenities = roomIds.isEmpty() ? Map.of() : rooms.findAmenitiesByRoomId(roomIds);
        Map<Long, SeatCounts> seatCounts = roomIds.isEmpty() ? Map.of() : seatCountsOf(roomIds);
        return found.map(room -> AdminRoomSummaryResponse.of(room, amenities.getOrDefault(room.getId(), Set.of()),
                seatCounts.getOrDefault(room.getId(), new SeatCounts(0, 0))));
    }

    /**
     * The room with this id, active or not, with all its seats. Two queries: the room with its
     * amenities, then its seats.
     *
     * @throws ResourceNotFoundException if no room has this id
     */
    @Transactional(readOnly = true)
    public AdminRoomDetailsResponse getRoom(long id) {
        return details(findRoom(id));
    }

    // ---- Rooms ----

    /**
     * Creates a room, with its amenities, active unless the request says otherwise.
     *
     * @throws DataIntegrityViolationException if another room has this code ({@code room_code_unique},
     *         answered with 409 {@code DUPLICATE_ROOM_CODE}). The database decides, so two
     *         concurrent requests for the same code can't both succeed.
     */
    public AdminRoomDetailsResponse createRoom(CreateRoomRequest request, CurrentUser admin) {
        OpeningHours hours = request.openingHours();
        Room room = new Room(request.code(), request.name(), request.floor(), request.roomType(),
                hours.opensAt(), hours.closesAt());
        room.changeDescription(request.description());
        room.replaceAmenities(request.amenitiesOrNone());
        if (!request.startsActive()) {
            room.deactivate();
        }
        Room created = rooms.saveAndFlush(room);
        log.info("Admin {} created room {} ({}, {})", admin.id(), created.getId(), created.getCode(),
                created.isActive() ? "active" : "inactive");
        return AdminRoomDetailsResponse.of(created, List.of());
    }

    /**
     * Changes the fields the request gives and keeps the others. A request that changes nothing
     * writes nothing and keeps the version.
     *
     * <p><strong>New opening hours must keep every reservation that blocks them.</strong> A request
     * with opening hours locks the room's row ({@code FOR NO KEY UPDATE}) before anything else, as a
     * deactivation does, and if the hours differ from the current ones, counts the room's confirmed
     * or checked-in reservations that haven't ended and wouldn't fit them
     * ({@link ActiveReservations#countOutsideOpeningHours}). If there's one, the whole request is
     * refused with 409 {@code OPENING_HOURS_CONFLICT}, before any field changes: a new name sent with
     * the hours isn't applied either. Reservations are never cancelled or shortened to make room for
     * new hours.
     *
     * <p>The lock waits for every booking of the room under way, which holds the row's shared lock,
     * and makes every later one wait until this transaction ends. A booking that went first has
     * committed by the time the count runs, so it's counted; one that comes later reads the new hours
     * with its lock, and is checked against them. Either way, no reservation ends up outside its
     * room's hours. A request without opening hours takes no lock and looks at no reservation.
     *
     * @throws ResourceNotFoundException       if no room has this id
     * @throws ResourceConflictException       if the request's version isn't the room's, or
     *         ({@code OPENING_HOURS_CONFLICT}) if the new hours would leave out a reservation
     * @throws OptimisticLockingFailureException if another update was committed meanwhile
     * @throws DataIntegrityViolationException if the new code belongs to another room
     */
    public AdminRoomDetailsResponse updateRoom(long id, UpdateRoomRequest request, CurrentUser admin) {
        OpeningHours newHours = request.openingHours();
        // The lock comes first, before the room is loaded: loaded earlier, the entity would keep the
        // state it was read with, whatever the locking query returned.
        Room room = newHours == null ? findRoom(id) : rooms.lockForUpdate(id).orElseThrow(() -> roomNotFound(id));
        requireVersion("Room", id, room.getVersion(), request.version());
        if (newHours != null && !newHours.equals(OpeningHours.of(room))) {
            requireReservationsFit(id, newHours);
        }
        if (request.code() != null) {
            room.changeCode(request.code());
        }
        if (request.name() != null) {
            room.rename(request.name());
        }
        if (request.floor() != null) {
            room.moveToFloor(request.floor());
        }
        if (request.roomType() != null) {
            room.changeType(request.roomType());
        }
        if (request.description() != null) {
            room.changeDescription(request.description());
        }
        if (request.openingHours() != null) {
            room.changeOpeningHours(request.openingHours().opensAt(), request.openingHours().closesAt());
        }
        if (request.amenities() != null) {
            room.replaceAmenities(request.amenities());
        }
        rooms.flush();
        events.publishEvent(new RoomChanged(id, RoomChanged.Scope.ROOM));
        logChange(admin, "updated room", id, request.version(), room.getVersion());
        return details(room);
    }

    /**
     * Activates or deactivates a room. Its seats keep their own status, so a reactivated room comes
     * back exactly as it was. Setting the status it already has changes nothing.
     *
     * <p>A deactivation locks the room's row ({@code FOR NO KEY UPDATE}) before anything else, then
     * refuses while any of its seats has a reservation that blocks it ({@link ActiveReservations}).
     * The lock waits for every booking in the room under way, which holds the row's shared lock, and
     * makes every later one wait until this transaction ends. Activating needs neither.
     *
     * @throws ResourceNotFoundException       if no room has this id
     * @throws ResourceConflictException       if the request's version isn't the room's, or
     *         ({@code ROOM_HAS_ACTIVE_RESERVATIONS}) if a reservation blocks the deactivation
     * @throws OptimisticLockingFailureException if another update was committed meanwhile
     */
    public AdminRoomDetailsResponse changeRoomStatus(long id, UpdateRoomStatusRequest request, CurrentUser admin) {
        Room room = request.active() ? findRoom(id) : rooms.lockForUpdate(id).orElseThrow(() -> roomNotFound(id));
        requireVersion("Room", id, room.getVersion(), request.version());
        if (request.active()) {
            room.activate();
        } else if (room.isActive()) {
            if (reservations.existForRoom(id, clock.instant())) {
                throw new ResourceConflictException(ErrorCode.ROOM_HAS_ACTIVE_RESERVATIONS, "Room " + id
                        + " has confirmed or checked-in reservations that haven't ended, so it can't be deactivated. "
                        + "Nothing was changed. Reservations are never cancelled automatically: cancel them first, "
                        + "or deactivate the room once they have ended.");
            }
            room.deactivate();
        }
        rooms.flush();
        events.publishEvent(new RoomChanged(id, RoomChanged.Scope.ROOM));
        logChange(admin, request.active() ? "activated room" : "deactivated room", id, request.version(),
                room.getVersion());
        return details(room);
    }

    // ---- Seats ----

    /**
     * Creates seats in a room, active or not, all of them or none. They start in service.
     *
     * <p>Labels already taken in the room, by active or retired seats, are refused up front with a
     * message that names them. That check can't see seats another transaction is inserting at the same
     * moment, so the unique constraint {@code seat_room_label_unique} remains the authority: if it
     * rejects any insert, the exception rolls the whole batch back.
     *
     * @return the new seats, in the request's order
     * @throws ResourceNotFoundException       if no room has this id
     * @throws ResourceConflictException       if the room already has one of the labels
     * @throws DataIntegrityViolationException if a concurrent request took one of the labels first
     */
    public List<AdminSeatResponse> addSeats(long roomId, CreateSeatsRequest request, CurrentUser admin) {
        Room room = rooms.findById(roomId).orElseThrow(() -> roomNotFound(roomId));
        List<String> labels = request.seats().stream().map(CreateSeatsRequest.NewSeat::label).toList();
        List<String> taken = seats.findLabelsInRoom(roomId, labels);
        if (!taken.isEmpty()) {
            throw new ResourceConflictException(ErrorCode.DUPLICATE_SEAT_LABEL, labelsTaken(roomId, taken));
        }
        List<Seat> created = new ArrayList<>();
        for (CreateSeatsRequest.NewSeat seat : request.seats()) {
            created.add(seat.toSeat(room));
        }
        seats.saveAllAndFlush(created);
        events.publishEvent(new RoomChanged(roomId, RoomChanged.Scope.SEATS));
        log.info("Admin {} added seats to room {}: {} new", admin.id(), roomId, created.size());
        return created.stream().map(AdminSeatResponse::of).toList();
    }

    /**
     * Changes the fields the request gives and keeps the others. The seat never changes rooms.
     *
     * <p>A request that retires the seat ({@code active: false}) locks the seat's row
     * ({@code FOR NO KEY UPDATE}) before anything else, then refuses while the seat has a
     * reservation that blocks it ({@link ActiveReservations}). The lock waits for a booking of the
     * seat under way, and makes every later one wait until this transaction ends. Any other change
     * needs neither.
     *
     * @throws ResourceNotFoundException       if no seat has this id
     * @throws ResourceConflictException       if the request's version isn't the seat's, or
     *         ({@code SEAT_HAS_ACTIVE_RESERVATIONS}) if a reservation blocks the retirement
     * @throws OptimisticLockingFailureException if another update was committed meanwhile
     * @throws DataIntegrityViolationException if another seat of the room has the new label
     */
    public AdminSeatResponse updateSeat(long id, UpdateSeatRequest request, CurrentUser admin) {
        boolean retiring = Boolean.FALSE.equals(request.active());
        Seat seat = (retiring ? seats.lockForUpdate(id) : seats.findById(id))
                .orElseThrow(() -> ResourceNotFoundException.of("Seat", id));
        requireVersion("Seat", id, seat.getVersion(), request.version());
        if (retiring && seat.isActive() && reservations.existForSeat(id, clock.instant())) {
            throw new ResourceConflictException(ErrorCode.SEAT_HAS_ACTIVE_RESERVATIONS, "Seat " + id
                    + " has confirmed or checked-in reservations that haven't ended, so it can't be retired. "
                    + "Nothing was changed. Reservations are never cancelled automatically: cancel them first, "
                    + "or retire the seat once they have ended.");
        }
        if (request.label() != null) {
            seat.relabel(request.label());
        }
        if (request.hasPowerOutlet() != null || request.nearWindow() != null) {
            seat.changeFeatures(
                    request.hasPowerOutlet() != null ? request.hasPowerOutlet() : seat.hasPowerOutlet(),
                    request.nearWindow() != null ? request.nearWindow() : seat.isNearWindow());
        }
        if (request.active() != null) {
            if (request.active()) {
                seat.activate();
            } else {
                seat.deactivate();
            }
        }
        seats.flush();
        events.publishEvent(new RoomChanged(seat.getRoomId(), RoomChanged.Scope.SEATS));
        logChange(admin, "updated seat", id, request.version(), seat.getVersion());
        return AdminSeatResponse.of(seat);
    }

    // ---- Helpers ----

    /** Refuses new opening hours that would leave out a reservation that blocks them. */
    private void requireReservationsFit(long roomId, OpeningHours newHours) {
        long outside = reservations.countOutsideOpeningHours(roomId, newHours.opensAt(), newHours.closesAt(),
                clock.instant());
        if (outside > 0) {
            String reservationsText = outside == 1 ? "1 confirmed or checked-in reservation that hasn't"
                    : outside + " confirmed or checked-in reservations that haven't";
            throw new ResourceConflictException(ErrorCode.OPENING_HOURS_CONFLICT, "The new opening hours of room "
                    + roomId + ", " + newHours.opensAt().format(HOURS) + " to " + newHours.closesAt().format(HOURS)
                    + ", would leave out " + reservationsText + " ended. Nothing was changed. Reservations are never "
                    + "cancelled or moved automatically: cancel them first, or change the hours once they have ended.");
        }
    }

    private Room findRoom(long id) {
        return rooms.findWithAmenitiesById(id).orElseThrow(() -> roomNotFound(id));
    }

    private AdminRoomDetailsResponse details(Room room) {
        return AdminRoomDetailsResponse.of(room, seats.findByRoom_IdOrderByLabel(room.getId()));
    }

    private Map<Long, SeatCounts> seatCountsOf(List<Long> roomIds) {
        return seats.countSeatsOfRooms(roomIds).stream()
                .collect(Collectors.toMap(RoomSeatCounts::roomId, RoomSeatCounts::counts));
    }

    /**
     * The first layer of optimistic locking: the client's copy must be the current one. Comparing
     * here, not only in the {@code UPDATE}, catches a stale copy even when nothing would change.
     */
    private static void requireVersion(String resource, long id, long current, long expected) {
        if (current != expected) {
            throw new ResourceConflictException(ErrorCode.OPTIMISTIC_LOCK_CONFLICT, resource + " " + id
                    + " is at version " + current + ", not " + expected + ": it was changed in the meantime. "
                    + "Reload it and apply the change again.");
        }
    }

    private static void logChange(CurrentUser admin, String action, long id, long fromVersion, long toVersion) {
        if (toVersion == fromVersion) {
            log.info("Admin {} {} {}: nothing to change (version {})", admin.id(), action, id, fromVersion);
        } else {
            log.info("Admin {} {} {} (version {} -> {})", admin.id(), action, id, fromVersion, toVersion);
        }
    }

    /** The labels come from validated input: letters, digits and hyphens only. */
    private static String labelsTaken(long roomId, List<String> taken) {
        List<String> sorted = taken.stream().sorted(SeatLabels.NATURAL_ORDER).toList();
        String named = String.join(", ", sorted.subList(0, Math.min(LABELS_NAMED, sorted.size())));
        String rest = sorted.size() > LABELS_NAMED ? " and " + (sorted.size() - LABELS_NAMED) + " more" : "";
        return "Room " + roomId + " already has seats labeled " + named + rest
                + ". Labels are unique within a room, retired seats included. No seat was created.";
    }

    private static ResourceNotFoundException roomNotFound(long id) {
        return ResourceNotFoundException.of("Room", id);
    }
}

package com.studyroom.room;

import static com.studyroom.room.Amenity.DISPLAY_SCREEN;
import static com.studyroom.room.Amenity.MONITOR;
import static com.studyroom.room.Amenity.PROJECTOR;
import static com.studyroom.room.Amenity.WHITEBOARD;
import static com.studyroom.room.RoomType.COMPUTER;
import static com.studyroom.room.RoomType.GROUP;
import static com.studyroom.room.RoomType.QUIET;

import java.time.LocalTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.IntPredicate;
import org.springframework.boot.test.context.TestComponent;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * A fixed set of rooms and seats for the room browsing and room management tests. {@link #reset()}
 * replaces every room in the database with exactly this set, committed, so each test starts from the
 * same data, whatever the previous test changed.
 *
 * <p><strong>It deletes every room, seat and amenity first.</strong> Use it only in a context whose
 * database no other kind of test shares: the room module's integration tests import it, and nothing
 * else does.
 *
 * <p>Rooms are created in the order below, which isn't code order: ids increase in this order, and
 * they break ties when sorting. So every sort order of the fixture is different, and ties show.
 *
 * <pre>
 * code   name                 floor type      active amenities                             seats (active of all)
 * Q-201  Quiet Loft             2   QUIET     yes    WHITEBOARD                            10 of 12  A1-A6, B1-B4 (B5, B6 retired)
 * Q-101  Atrium Reading Room    1   QUIET     yes    -                                     12 of 12  A1 to A12
 * Q-301  Silent Room            3   QUIET     yes    -                                      4 of 4   no description
 * G-201  Group Study            2   GROUP     yes    WHITEBOARD                             8 of 8   same name as G-101
 * G-101  Group Study            1   GROUP     yes    WHITEBOARD, PROJECTOR, DISPLAY_SCREEN  6 of 6
 * G-202  Project Room           2   GROUP     yes    PROJECTOR                              0 of 3   every seat retired
 * C-101  Computer Lab           1   COMPUTER  yes    MONITOR, PROJECTOR                    14 of 14  PC01 to PC14
 * X-201  Closed Room            2   QUIET     NO     WHITEBOARD, PROJECTOR                 20 of 20  matches many filters
 * </pre>
 *
 * <p>Seat features: a seat has a power outlet when its number is odd, and is by a window when its
 * number is 1 or 2.
 */
@TestComponent
class TestRooms {

    /** The active rooms, in code order. */
    static final List<String> ACTIVE_BY_CODE = List.of("C-101", "G-101", "G-201", "G-202", "Q-101", "Q-201", "Q-301");
    static final String INACTIVE = "X-201";

    private final RoomRepository rooms;
    private final SeatRepository seats;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;

    TestRooms(RoomRepository rooms, SeatRepository seats, JdbcTemplate jdbc, PlatformTransactionManager transactionManager) {
        this.rooms = rooms;
        this.seats = seats;
        this.jdbc = jdbc;
        this.transaction = new TransactionTemplate(transactionManager);
    }

    /** Replaces every room in the database with the fixture, and returns the rooms' ids by code. */
    Map<String, Long> reset() {
        return transaction.execute(status -> {
            jdbc.update("DELETE FROM seat");
            jdbc.update("DELETE FROM room_amenity");
            jdbc.update("DELETE FROM room");
            Map<String, Long> ids = new LinkedHashMap<>();
            ids.put("Q-201", room("Q-201", "Quiet Loft", 2, QUIET, "09:00", "21:00", "Quiet desks under the roof.",
                    true, Set.of(WHITEBOARD), labels("A1", "A2", "A3", "A4", "A5", "A6", "B1", "B2", "B3", "B4", "B5", "B6"),
                    number -> false, "B5", "B6"));
            // Q-101's seats are saved out of order, so their listed order can't be the insertion order.
            ids.put("Q-101", room("Q-101", "Atrium Reading Room", 1, QUIET, "08:00", "22:00", "Silent desks under the skylight.",
                    true, Set.of(), labels("A10", "A2", "A12", "A1", "A11", "A3", "A9", "A4", "A8", "A5", "A7", "A6"), number -> false));
            ids.put("Q-301", room("Q-301", "Silent Room", 3, QUIET, "07:30", "23:00", null,
                    true, Set.of(), labels("A1", "A2", "A3", "A4"), number -> false));
            ids.put("G-201", room("G-201", "Group Study", 2, GROUP, "08:00", "22:00", "A table for eight.",
                    true, Set.of(WHITEBOARD), labels("A1", "A2", "A3", "A4", "A5", "A6", "A7", "A8"), number -> false));
            ids.put("G-101", room("G-101", "Group Study", 1, GROUP, "08:00", "22:00", "A table for six.",
                    true, Set.of(DISPLAY_SCREEN, WHITEBOARD, PROJECTOR), labels("A1", "A2", "A3", "A4", "A5", "A6"), number -> false));
            ids.put("G-202", room("G-202", "Project Room", 2, GROUP, "10:00", "18:00", "Closed for refurbishment.",
                    true, Set.of(PROJECTOR), labels("A1", "A2", "A3"), number -> true));
            ids.put("C-101", room("C-101", "Computer Lab", 1, COMPUTER, "08:00", "21:00", "Fourteen workstations.",
                    true, Set.of(MONITOR, PROJECTOR), workstations(14), number -> false));
            ids.put(INACTIVE, room(INACTIVE, "Closed Room", 2, QUIET, "08:00", "22:00", "No longer in use.",
                    false, Set.of(WHITEBOARD, PROJECTOR), workstations(20), number -> false));
            return ids;
        });
    }

    /**
     * Saves a room with its amenities and seats.
     *
     * @param retiredByNumber which seat numbers are retired
     * @param retiredLabels   further seats to retire, by label
     */
    private long room(String code, String name, int floor, RoomType type, String opensAt, String closesAt,
            String description, boolean active, Set<Amenity> amenities, List<String> labels,
            IntPredicate retiredByNumber, String... retiredLabels) {
        Room room = new Room(code, name, floor, type, LocalTime.parse(opensAt), LocalTime.parse(closesAt));
        room.changeDescription(description);
        amenities.forEach(room::addAmenity);
        if (!active) {
            room.deactivate();
        }
        Room saved = rooms.save(room);
        List<String> retired = List.of(retiredLabels);
        List<Seat> roomSeats = new ArrayList<>();
        for (String label : labels) {
            int number = numberOf(label);
            Seat seat = new Seat(saved, label, number % 2 == 1, number <= 2);
            if (retiredByNumber.test(number) || retired.contains(label)) {
                seat.deactivate();
            }
            roomSeats.add(seat);
        }
        seats.saveAll(roomSeats);
        return saved.getId();
    }

    private static List<String> labels(String... labels) {
        return List.of(labels);
    }

    private static List<String> workstations(int count) {
        List<String> labels = new ArrayList<>();
        for (int number = 1; number <= count; number++) {
            labels.add(String.format(Locale.ROOT, "PC%02d", number));
        }
        return labels;
    }

    /** The number in a label such as A12 or PC07. */
    static int numberOf(String label) {
        return Integer.parseInt(label.replaceAll("\\D", ""));
    }
}

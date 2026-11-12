package com.studyroom.demo;

import static com.studyroom.room.Amenity.DISPLAY_SCREEN;
import static com.studyroom.room.Amenity.MONITOR;
import static com.studyroom.room.Amenity.PROJECTOR;
import static com.studyroom.room.Amenity.WHITEBOARD;
import static com.studyroom.room.RoomType.COMPUTER;
import static com.studyroom.room.RoomType.GROUP;
import static com.studyroom.room.RoomType.QUIET;

import com.studyroom.room.Amenity;
import com.studyroom.room.RoomType;
import com.studyroom.user.Role;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * The demo dataset, as plain data: ten study rooms with 120 seats on three floors, one
 * administrator and ten students. {@link DemoDataSeeder} writes it.
 *
 * <ul>
 *   <li><strong>Floor 1</strong>, by the entrance: the two computer labs and two small group
 *       rooms.</li>
 *   <li><strong>Floor 2:</strong> the main quiet reading rooms and two larger group rooms.</li>
 *   <li><strong>Floor 3</strong>, the silent floor: two quiet rooms, one with the longest
 *       hours.</li>
 * </ul>
 *
 * <p>Seat labels follow the room's furniture: lettered rows of numbered desks ({@code A1},
 * {@code A2}, ..., {@code B1}) in quiet and group rooms, numbered workstations ({@code PC01}) in
 * computer labs.
 *
 * <p>Every email is under {@code example.test}. The {@code .test} top-level domain is reserved
 * (RFC 6761), so no real person can own one of these addresses. There are no passwords here: every
 * demo account gets the one configured in {@code app.demo.password}.
 */
final class DemoCatalog {

    static final List<DemoRoom> ROOMS = List.of(
            // ---- Quiet rooms: desks in rows, power at the end of each row or at every desk ----
            room("Q01", "Main Quiet Reading Room", 2, QUIET, "08:00", "22:00",
                    "The library's largest silent room, with a front row of window desks.",
                    Set.of(), rows(4, 5, Outlets.ROW_ENDS, Windows.FRONT_ROW)),
            room("Q02", "East Quiet Study", 2, QUIET, "08:00", "22:00",
                    "Quiet desks overlooking the east courtyard.",
                    Set.of(), rows(4, 4, Outlets.ROW_ENDS, Windows.FRONT_ROW)),
            room("Q03", "Silent Study Room", 3, QUIET, "07:30", "23:00",
                    "The silent floor's long-hours room: no talking, no phone calls.",
                    Set.of(), rows(4, 4, Outlets.ROW_ENDS, Windows.RIGHT_WALL)),
            room("Q04", "Postgraduate Reading Room", 3, QUIET, "09:00", "21:00",
                    "Twelve reading carrels, each with its own power outlet.",
                    Set.of(), rows(3, 4, Outlets.EVERY_SEAT, Windows.FRONT_ROW)),

            // ---- Group rooms: one shared table, a power hub at every seat ----
            room("G01", "Maple Group Room", 1, GROUP, "08:00", "22:00",
                    "A table for six with a whiteboard and a wall screen for laptops.",
                    Set.of(WHITEBOARD, DISPLAY_SCREEN), rows(2, 3, Outlets.EVERY_SEAT, Windows.FRONT_ROW)),
            room("G02", "Cedar Group Room", 1, GROUP, "08:00", "22:00",
                    "A windowless table for six with a whiteboard.",
                    Set.of(WHITEBOARD), rows(2, 3, Outlets.EVERY_SEAT, Windows.NONE)),
            room("G03", "Birch Project Room", 2, GROUP, "08:00", "22:00",
                    "A project table for eight with a whiteboard and a ceiling projector.",
                    Set.of(WHITEBOARD, PROJECTOR), rows(2, 4, Outlets.EVERY_SEAT, Windows.RIGHT_WALL)),
            room("G04", "Willow Seminar Room", 2, GROUP, "09:00", "21:00",
                    "A seminar table for eight with a projector, a wall screen and a whiteboard.",
                    Set.of(WHITEBOARD, PROJECTOR, DISPLAY_SCREEN), rows(2, 4, Outlets.EVERY_SEAT, Windows.NONE)),

            // ---- Computer labs: numbered workstations, all powered ----
            room("C01", "Computer Lab 1", 1, COMPUTER, "08:00", "21:00",
                    "Fourteen workstations with dual monitors, and a projector for library workshops.",
                    Set.of(MONITOR, PROJECTOR), workstations(14, 0)),
            room("C02", "Digital Media Lab", 1, COMPUTER, "09:00", "21:00",
                    "Workstations with large monitors for media work, four of them along the window.",
                    Set.of(MONITOR, DISPLAY_SCREEN), workstations(14, 4)));

    static final List<DemoAccount> ACCOUNTS = List.of(
            new DemoAccount("admin@example.test", "Demo Administrator", Role.ADMIN),
            new DemoAccount("student01@example.test", "Ava Thompson", Role.STUDENT),
            new DemoAccount("student02@example.test", "Liam Chen", Role.STUDENT),
            new DemoAccount("student03@example.test", "Sofia Garcia", Role.STUDENT),
            new DemoAccount("student04@example.test", "Noah Okafor", Role.STUDENT),
            new DemoAccount("student05@example.test", "Mia Kowalski", Role.STUDENT),
            new DemoAccount("student06@example.test", "Ethan Nguyen", Role.STUDENT),
            new DemoAccount("student07@example.test", "Zara Ahmed", Role.STUDENT),
            new DemoAccount("student08@example.test", "Lucas Rossi", Role.STUDENT),
            new DemoAccount("student09@example.test", "Hana Suzuki", Role.STUDENT),
            new DemoAccount("student10@example.test", "Omar Haddad", Role.STUDENT));

    private DemoCatalog() {
    }

    /** A demo room with its amenities and seats. Codes and labels are already in normalized form. */
    record DemoRoom(String code, String name, int floor, RoomType type, LocalTime opensAt, LocalTime closesAt,
            String description, Set<Amenity> amenities, List<DemoSeat> seats) {
    }

    record DemoSeat(String label, boolean powerOutlet, boolean nearWindow) {
    }

    /** A demo account. Its password is the configured demo password, never part of the catalog. */
    record DemoAccount(String email, String fullName, Role role) {
    }

    /** Where a room's power outlets are. */
    private enum Outlets { EVERY_SEAT, ROW_ENDS }

    /** Which of a room's seats are by a window. */
    private enum Windows { NONE, FRONT_ROW, RIGHT_WALL }

    private static DemoRoom room(String code, String name, int floor, RoomType type, String opensAt, String closesAt,
            String description, Set<Amenity> amenities, List<DemoSeat> seats) {
        Set<Amenity> amenitySet = amenities.isEmpty() ? EnumSet.noneOf(Amenity.class) : EnumSet.copyOf(amenities);
        return new DemoRoom(code, name, floor, type, LocalTime.parse(opensAt), LocalTime.parse(closesAt), description,
                Collections.unmodifiableSet(amenitySet), seats);
    }

    /** Desks in lettered rows, numbered from the left: A1, A2, ..., then B1, B2, ... */
    private static List<DemoSeat> rows(int rows, int seatsPerRow, Outlets outlets, Windows windows) {
        List<DemoSeat> seats = new ArrayList<>();
        for (int row = 0; row < rows; row++) {
            for (int number = 1; number <= seatsPerRow; number++) {
                boolean power = outlets == Outlets.EVERY_SEAT || number == 1 || number == seatsPerRow;
                boolean window = switch (windows) {
                    case NONE -> false;
                    case FRONT_ROW -> row == 0;
                    case RIGHT_WALL -> number == seatsPerRow;
                };
                seats.add(new DemoSeat((char) ('A' + row) + Integer.toString(number), power, window));
            }
        }
        return List.copyOf(seats);
    }

    /** Workstations PC01, PC02, ..., all with power; the first {@code byWindow} are along a window. */
    private static List<DemoSeat> workstations(int count, int byWindow) {
        List<DemoSeat> seats = new ArrayList<>();
        for (int number = 1; number <= count; number++) {
            seats.add(new DemoSeat(String.format(Locale.ROOT, "PC%02d", number), true, number <= byWindow));
        }
        return List.copyOf(seats);
    }
}

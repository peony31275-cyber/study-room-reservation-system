package com.studyroom.demo;

import static com.studyroom.room.Amenity.DISPLAY_SCREEN;
import static com.studyroom.room.Amenity.MONITOR;
import static com.studyroom.room.Amenity.PROJECTOR;
import static com.studyroom.room.Amenity.WHITEBOARD;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import com.studyroom.demo.DemoCatalog.DemoAccount;
import com.studyroom.demo.DemoCatalog.DemoRoom;
import com.studyroom.demo.DemoCatalog.DemoSeat;
import com.studyroom.room.Amenity;
import com.studyroom.room.RoomType;
import com.studyroom.user.Role;
import com.studyroom.user.User;
import java.lang.reflect.RecordComponent;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

/**
 * The demo dataset itself, without a database: exactly the specified rooms and seats, values the
 * schema accepts, and accounts at reserved addresses.
 */
class DemoCatalogTest {

    /** The format the V2 migration enforces for room codes and seat labels. */
    private static final Pattern IDENTIFIER = Pattern.compile("^[A-Z0-9]+(-[A-Z0-9]+)*$");

    // ---- Rooms and seats ----

    @Test
    void tenRoomsWith120SeatsAsSpecified() {
        assertThat(DemoCatalog.ROOMS)
                .extracting(DemoRoom::code, room -> room.seats().size())
                .containsExactly(
                        tuple("Q01", 20), tuple("Q02", 16), tuple("Q03", 16), tuple("Q04", 12),
                        tuple("G01", 6), tuple("G02", 6), tuple("G03", 8), tuple("G04", 8),
                        tuple("C01", 14), tuple("C02", 14));
        assertThat(seats(room -> true)).isEqualTo(120);
    }

    @Test
    void theCodeTellsTheRoomType() {
        Map<RoomType, String> prefixes = Map.of(RoomType.QUIET, "Q", RoomType.GROUP, "G", RoomType.COMPUTER, "C");

        assertThat(DemoCatalog.ROOMS).allSatisfy(room -> assertThat(room.code()).startsWith(prefixes.get(room.type())));
        assertThat(DemoCatalog.ROOMS.stream().collect(Collectors.groupingBy(DemoRoom::type, Collectors.counting())))
                .isEqualTo(Map.of(RoomType.QUIET, 4L, RoomType.GROUP, 4L, RoomType.COMPUTER, 2L));
        assertThat(seats(room -> room.type() == RoomType.QUIET)).isEqualTo(64);
        assertThat(seats(room -> room.type() == RoomType.GROUP)).isEqualTo(28);
        assertThat(seats(room -> room.type() == RoomType.COMPUTER)).isEqualTo(28);
    }

    @Test
    void theRoomsAreSpreadOverThreeFloors() {
        assertThat(DemoCatalog.ROOMS.stream().collect(Collectors.groupingBy(DemoRoom::floor, Collectors.counting())))
                .isEqualTo(Map.of(1, 4L, 2, 4L, 3, 2L));
    }

    @Test
    void everyRoomAndSeatFitsTheSchema() {
        assertThat(DemoCatalog.ROOMS).allSatisfy(room -> {
            assertThat(room.code()).matches(IDENTIFIER).hasSizeLessThanOrEqualTo(20);
            assertThat(room.name()).isNotBlank().hasSizeLessThanOrEqualTo(100);
            assertThat(room.description()).isNotBlank().hasSizeLessThanOrEqualTo(500);
            assertThat(room.closesAt()).as("opening hours within one day").isAfter(room.opensAt());
            assertThat(room.seats()).extracting(DemoSeat::label)
                    .allSatisfy(label -> assertThat(label).matches(IDENTIFIER).hasSizeLessThanOrEqualTo(10))
                    .doesNotHaveDuplicates();
        });
        assertThat(DemoCatalog.ROOMS).extracting(DemoRoom::code).doesNotHaveDuplicates();
    }

    @Test
    void amenitiesSuitEachKindOfRoom() {
        Map<String, Set<Amenity>> amenities = DemoCatalog.ROOMS.stream()
                .collect(Collectors.toMap(DemoRoom::code, DemoRoom::amenities));

        assertThat(amenities).isEqualTo(Map.of(
                "Q01", Set.of(), "Q02", Set.of(), "Q03", Set.of(), "Q04", Set.of(),
                "G01", Set.of(WHITEBOARD, DISPLAY_SCREEN), "G02", Set.of(WHITEBOARD),
                "G03", Set.of(WHITEBOARD, PROJECTOR), "G04", Set.of(WHITEBOARD, PROJECTOR, DISPLAY_SCREEN),
                "C01", Set.of(MONITOR, PROJECTOR), "C02", Set.of(MONITOR, DISPLAY_SCREEN)));
    }

    @Test
    void seatLabelsFollowTheFurniture() {
        assertThat(room("Q01").seats()).extracting(DemoSeat::label).startsWith("A1", "A2", "A3", "A4", "A5", "B1").endsWith("D5");
        assertThat(room("G01").seats()).extracting(DemoSeat::label).containsExactly("A1", "A2", "A3", "B1", "B2", "B3");
        assertThat(room("C01").seats()).extracting(DemoSeat::label).startsWith("PC01", "PC02").endsWith("PC14");
    }

    @Test
    void powerOutletsAndWindowSeatsAreRealistic() {
        // Quiet rooms have outlets at the end of each row, the postgraduate carrels at every desk.
        assertThat(room("Q01").seats()).filteredOn(DemoSeat::powerOutlet).extracting(DemoSeat::label)
                .containsExactly("A1", "A5", "B1", "B5", "C1", "C5", "D1", "D5");
        assertThat(room("Q04").seats()).allMatch(DemoSeat::powerOutlet);
        // Group tables and computer workstations are powered at every seat.
        assertThat(DemoCatalog.ROOMS).filteredOn(room -> room.type() != RoomType.QUIET)
                .allSatisfy(room -> assertThat(room.seats()).allMatch(DemoSeat::powerOutlet));
        // Window seats: Q01's front row, Q03's right wall, none in Computer Lab 1, four in C02.
        assertThat(room("Q01").seats()).filteredOn(DemoSeat::nearWindow).extracting(DemoSeat::label)
                .containsExactly("A1", "A2", "A3", "A4", "A5");
        assertThat(room("Q03").seats()).filteredOn(DemoSeat::nearWindow).extracting(DemoSeat::label)
                .containsExactly("A4", "B4", "C4", "D4");
        assertThat(room("C01").seats()).noneMatch(DemoSeat::nearWindow);
        assertThat(room("C02").seats()).filteredOn(DemoSeat::nearWindow).extracting(DemoSeat::label)
                .containsExactly("PC01", "PC02", "PC03", "PC04");
        assertThat(seatsWhere(DemoSeat::powerOutlet)).isEqualTo(92);
        assertThat(seatsWhere(DemoSeat::nearWindow)).isEqualTo(26);
    }

    // ---- Accounts ----

    @Test
    void oneAdministratorAndTenStudentsAtReservedAddresses() {
        assertThat(DemoCatalog.ACCOUNTS).hasSize(11);
        assertThat(DemoCatalog.ACCOUNTS).filteredOn(account -> account.role() == Role.ADMIN)
                .extracting(DemoAccount::email).containsExactly("admin@example.test");
        assertThat(DemoCatalog.ACCOUNTS).filteredOn(account -> account.role() == Role.STUDENT)
                .extracting(DemoAccount::email).containsExactly(
                        "student01@example.test", "student02@example.test", "student03@example.test",
                        "student04@example.test", "student05@example.test", "student06@example.test",
                        "student07@example.test", "student08@example.test", "student09@example.test",
                        "student10@example.test");
        assertThat(DemoCatalog.ACCOUNTS).allSatisfy(account -> {
            assertThat(account.email()).endsWith("@example.test").isEqualTo(User.normalizeEmail(account.email()));
            assertThat(account.fullName()).isNotBlank().hasSizeLessThanOrEqualTo(100);
        });
    }

    @Test
    void theCatalogHoldsNoPasswords() {
        assertThat(DemoAccount.class.getRecordComponents())
                .extracting(RecordComponent::getName)
                .containsExactly("email", "fullName", "role");
    }

    private static DemoRoom room(String code) {
        return DemoCatalog.ROOMS.stream().filter(room -> room.code().equals(code)).findFirst().orElseThrow();
    }

    private static int seats(Predicate<DemoRoom> rooms) {
        return DemoCatalog.ROOMS.stream().filter(rooms).mapToInt(room -> room.seats().size()).sum();
    }

    private static long seatsWhere(Predicate<DemoSeat> seats) {
        return DemoCatalog.ROOMS.stream().flatMap(room -> room.seats().stream()).filter(seats).count();
    }
}

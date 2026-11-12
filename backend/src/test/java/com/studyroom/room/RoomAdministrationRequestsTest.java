package com.studyroom.room;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.entry;

import jakarta.validation.ConstraintViolation;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import jakarta.validation.ValidatorFactory;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EmptySource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * The administrators' request bodies: how they're normalized, and every rule they're validated
 * against, with Bean Validation as Spring MVC applies it to a {@code @Valid} body. Messages are exact:
 * they're what clients see. {@code AdminRoomControllerTest} checks how they reach clients over HTTP.
 */
class RoomAdministrationRequestsTest {

    private static final OpeningHours HOURS = new OpeningHours(LocalTime.of(8, 0), LocalTime.of(22, 0));

    private static ValidatorFactory validatorFactory;
    private static Validator validator;

    @BeforeAll
    static void createValidator() {
        validatorFactory = Validation.buildDefaultValidatorFactory();
        validator = validatorFactory.getValidator();
    }

    @AfterAll
    static void closeValidator() {
        validatorFactory.close();
    }

    // ---- Creating a room ----

    @Test
    void aCompleteRoomIsValidAndNormalizedBeforeValidation() {
        CreateRoomRequest request = new CreateRoomRequest("  l2-q05 ", "  West Reading Room ", 2, RoomType.QUIET,
                "  Desks by the west windows.\nNo phones.  ", HOURS, Set.of(Amenity.WHITEBOARD), false);

        assertThat(violations(request)).isEmpty();
        assertThat(request.code()).isEqualTo("L2-Q05").isEqualTo(Room.normalizeCode("  l2-q05 "));
        assertThat(request.name()).isEqualTo("West Reading Room");
        assertThat(request.description()).isEqualTo("Desks by the west windows.\nNo phones.");
        assertThat(request.startsActive()).isFalse();
    }

    @Test
    void onlyDescriptionAmenitiesAndStatusAreOptional() {
        CreateRoomRequest minimal = new CreateRoomRequest("G9", "Room", 1, RoomType.GROUP, null, HOURS, null, null);
        assertThat(violations(minimal)).isEmpty();
        assertThat(minimal.amenitiesOrNone()).isEmpty();
        assertThat(minimal.startsActive()).as("rooms start active unless the request says otherwise").isTrue();

        assertThat(violations(new CreateRoomRequest(null, null, null, null, null, null, null, null))).containsOnly(
                entry("code", List.of("must not be null")),
                entry("floor", List.of("must not be null")),
                entry("name", List.of("must not be null")),
                entry("openingHours", List.of("must not be null")),
                entry("roomType", List.of("must not be null")));
    }

    @ParameterizedTest
    @ValueSource(strings = {"L2_Q05", "L2--Q05", "-L2", "L2-", "L2 Q05", "É1", "L2.Q05", "Q 1"})
    void codesMayContainOnlyLettersDigitsAndSingleHyphens(String code) {
        assertThat(violations(room(code))).containsOnly(entry("code",
                List.of("may contain only letters and digits, with single hyphens between them, such as L2-Q03")));
    }

    @Test
    void codesAreAtMostTwentyCharactersOnceNormalized() {
        assertThat(violations(room("A".repeat(20)))).isEmpty();
        assertThat(violations(room(" " + "a".repeat(20) + " "))).as("surrounding whitespace doesn't count").isEmpty();
        assertThat(violations(room("A".repeat(21)))).containsOnly(entry("code", List.of("must be 1 to 20 characters long")));
        // Upper-casing can lengthen a code: "ß" becomes "SS", which is then too long.
        assertThat(violations(room("ß".repeat(11)))).containsOnly(entry("code", List.of("must be 1 to 20 characters long")));
    }

    @Test
    void codesAreCheckedInTheirStoredFormWhateverTheCaseSent() {
        assertThat(violations(room("l2-q05"))).isEmpty();
        assertThat(violations(room("L2-q05"))).isEmpty();
        // "ı" (dotless i) upper-cases to "I", so it's stored as a valid code; "é" doesn't become ASCII.
        assertThat(room("ı1").code()).isEqualTo("I1");
        assertThat(violations(room("é1"))).containsOnlyKeys("code");
    }

    @ParameterizedTest
    @EmptySource
    @ValueSource(strings = {"   ", "\t"})
    void aBlankCodeOrNameIsReportedOnceByItsLength(String blank) {
        assertThat(violations(new CreateRoomRequest(blank, blank, 1, RoomType.GROUP, null, HOURS, null, null))).containsOnly(
                entry("code", List.of("must be 1 to 20 characters long")),
                entry("name", List.of("must be 1 to 100 characters long")));
    }

    @Test
    void namesAreOneLineOfAtMostOneHundredCharacters() {
        assertThat(violations(named("N".repeat(100)))).isEmpty();
        assertThat(violations(named("N".repeat(101)))).containsOnly(entry("name", List.of("must be 1 to 100 characters long")));
        assertThat(violations(named("West\nRoom"))).containsOnly(
                entry("name", List.of("must not contain control characters, such as line breaks or tabs")));
        assertThat(violations(named("West\tRoom"))).containsOnly(
                entry("name", List.of("must not contain control characters, such as line breaks or tabs")));
    }

    @Test
    void floorsRangeFromMinusTenToTwoHundred() {
        assertThat(violations(onFloor(-10))).isEmpty();
        assertThat(violations(onFloor(200))).isEmpty();
        assertThat(violations(onFloor(-11))).containsOnly(entry("floor", List.of("must be between -10 and 200")));
        assertThat(violations(onFloor(201))).containsOnly(entry("floor", List.of("must be between -10 and 200")));
    }

    @Test
    void descriptionsMayHaveLineBreaksButNoOtherControlCharacters() {
        assertThat(violations(described("Line one\r\nLine two"))).isEmpty();
        assertThat(violations(described("D".repeat(500)))).isEmpty();
        assertThat(violations(described("D".repeat(501))))
                .containsOnly(entry("description", List.of("must be at most 500 characters")));
        assertThat(violations(described("Tab\there"))).containsOnly(
                entry("description", List.of("must not contain control characters other than line breaks")));
        assertThat(described("   ").description()).as("blank, stored as no description").isEmpty();
    }

    // ---- Opening hours ----

    @Test
    void openingHoursNeedBothTimes() {
        assertThat(violations(withHours(new OpeningHours(null, LocalTime.of(20, 0)))))
                .containsOnly(entry("openingHours.opensAt", List.of("must not be null")));
        assertThat(violations(withHours(new OpeningHours(null, null)))).containsOnly(
                entry("openingHours.closesAt", List.of("must not be null")),
                entry("openingHours.opensAt", List.of("must not be null")));
    }

    @Test
    void openingHoursMustEndAfterTheyStartOnTheSameDay() {
        String message = "must be after opensAt: opening hours can't cross midnight";
        assertThat(violations(withHours(new OpeningHours(LocalTime.of(22, 0), LocalTime.of(8, 0)))))
                .containsOnly(entry("openingHours.closesAt", List.of(message)));
        assertThat(violations(withHours(new OpeningHours(LocalTime.of(8, 0), LocalTime.of(8, 0)))))
                .containsOnly(entry("openingHours.closesAt", List.of(message)));
        assertThat(violations(withHours(new OpeningHours(LocalTime.MIDNIGHT, LocalTime.of(23, 59))))).isEmpty();
    }

    @Test
    void openingHoursAreWholeMinutes() {
        String message = "must be a whole minute, such as 08:00 or 21:30";
        assertThat(violations(withHours(new OpeningHours(LocalTime.of(8, 0, 30), LocalTime.of(22, 0, 0, 1)))))
                .containsOnly(entry("openingHours.closesAt", List.of(message)), entry("openingHours.opensAt", List.of(message)));
        assertThat(violations(withHours(new OpeningHours(LocalTime.of(7, 30), LocalTime.of(23, 59))))).isEmpty();
    }

    // ---- Changing a room ----

    @Test
    void aChangeNeedsOnlyTheVersion() {
        assertThat(violations(roomChange(null, null, null, null, null, 0L, null))).isEmpty();
        assertThat(violations(roomChange(null, null, null, null, null, null, null)))
                .containsOnly(entry("version", List.of("must not be null")));
        assertThat(violations(roomChange(null, null, null, null, null, -1L, null)))
                .containsOnly(entry("version", List.of("must not be negative")));
    }

    @Test
    void aChangedCodeOrNameFollowsTheCreationRulesAndCantBeBlank() {
        assertThat(violations(roomChange(" ", "\t", null, null, null, 1L, null))).containsOnly(
                entry("code", List.of("must be 1 to 20 characters long")),
                entry("name", List.of("must be 1 to 100 characters long")));
        assertThat(violations(roomChange("L2_Q05", "N".repeat(101), 201, null, null, 1L, null))).containsOnly(
                entry("code", List.of("may contain only letters and digits, with single hyphens between them, such as L2-Q03")),
                entry("floor", List.of("must be between -10 and 200")),
                entry("name", List.of("must be 1 to 100 characters long")));
        UpdateRoomRequest change = roomChange(" l2-q06 ", " New Name ", null, null, null, 1L, null);
        assertThat(change.code()).isEqualTo("L2-Q06");
        assertThat(change.name()).isEqualTo("New Name");
    }

    @Test
    void anEmptyDescriptionIsAValidChangeThatRemovesIt() {
        UpdateRoomRequest change = roomChange(null, null, null, "  ", null, 1L, null);

        assertThat(violations(change)).isEmpty();
        assertThat(change.description()).isEmpty();
    }

    @Test
    void changedOpeningHoursAreValidatedAsAPair() {
        assertThat(violations(roomChange(null, null, null, null, new OpeningHours(null, LocalTime.of(20, 0)), 1L, null)))
                .containsOnly(entry("openingHours.opensAt", List.of("must not be null")));
        assertThat(violations(roomChange(null, null, null, null, new OpeningHours(LocalTime.of(20, 0), LocalTime.of(9, 0)), 1L, null)))
                .containsOnly(entry("openingHours.closesAt", List.of("must be after opensAt: opening hours can't cross midnight")));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void theStatusCantBeChangedWithTheGeneralUpdate(boolean active) {
        assertThat(violations(roomChange(null, null, null, null, null, 1L, active))).containsOnly(
                entry("active", List.of("can't be changed here: use PATCH /api/v1/admin/rooms/<id>/status")));
    }

    @Test
    void aStatusChangeNeedsTheStatusAndTheVersion() {
        assertThat(violations(new UpdateRoomStatusRequest(false, 0L))).isEmpty();
        assertThat(violations(new UpdateRoomStatusRequest(null, null))).containsOnly(
                entry("active", List.of("must not be null")), entry("version", List.of("must not be null")));
        assertThat(violations(new UpdateRoomStatusRequest(true, -1L)))
                .containsOnly(entry("version", List.of("must not be negative")));
    }

    // ---- New seats ----

    @Test
    void newSeatLabelsAreNormalizedAndTheirFeaturesDefaultToFalse() {
        CreateSeatsRequest request = seats(" a1 ", "pc-07");

        assertThat(violations(request)).isEmpty();
        assertThat(request.seats()).extracting(CreateSeatsRequest.NewSeat::label).containsExactly("A1", "PC-07");
        assertThat(request.seats().get(0).label()).isEqualTo(Seat.normalizeLabel(" a1 "));
        Seat seat = request.seats().get(0).toSeat(new Room("G1", "Room", 1, RoomType.GROUP, LocalTime.of(8, 0),
                LocalTime.of(22, 0)));
        assertThat(seat.hasPowerOutlet()).isFalse();
        assertThat(seat.isNearWindow()).isFalse();
        assertThat(seat.isActive()).isTrue();
    }

    @Test
    void aBatchHasOneToTwoHundredSeats() {
        String message = "must list 1 to 200 seats";
        assertThat(violations(new CreateSeatsRequest(null))).containsOnly(entry("seats", List.of("must not be null")));
        assertThat(violations(new CreateSeatsRequest(List.of()))).containsOnly(entry("seats", List.of(message)));
        assertThat(violations(seats(numbered(200)))).isEmpty();
        assertThat(violations(seats(numbered(201)))).containsOnly(entry("seats", List.of(message)));
    }

    @Test
    void everyNewSeatNeedsAValidLabel() {
        CreateSeatsRequest request = new CreateSeatsRequest(Arrays.asList(
                newSeat("A1"), null, newSeat(" "), newSeat("A_2"), newSeat("A".repeat(11)), newSeat(null)));

        assertThat(violations(request)).containsOnly(
                entry("seats[1]", List.of("must not be null")),
                entry("seats[2].label", List.of("must be 1 to 10 characters long")),
                entry("seats[3].label", List.of("may contain only letters and digits, with single hyphens between them, "
                        + "such as A12")),
                entry("seats[4].label", List.of("must be 1 to 10 characters long")),
                entry("seats[5].label", List.of("must not be null")));
    }

    @Test
    void labelsMustBeDistinctWithinTheRequestOnceNormalized() {
        CreateSeatsRequest request = seats("A1", "B1", "a1", "B2", " A1 ", "b1");

        assertThat(violations(request)).containsOnly(
                entry("seats[2].label", List.of("repeats the label of seats[0]")),
                entry("seats[4].label", List.of("repeats the label of seats[0]")),
                entry("seats[5].label", List.of("repeats the label of seats[1]")));
    }

    // ---- Changing a seat ----

    @Test
    void aSeatChangeNeedsOnlyTheVersionAndFollowsTheLabelRules() {
        assertThat(violations(seatChange(null, 0L, null))).isEmpty();
        assertThat(violations(seatChange(null, null, null))).containsOnly(entry("version", List.of("must not be null")));
        assertThat(violations(seatChange("  ", 0L, null))).containsOnly(entry("label", List.of("must be 1 to 10 characters long")));
        assertThat(violations(seatChange("A-", 0L, null))).containsOnly(entry("label",
                List.of("may contain only letters and digits, with single hyphens between them, such as A12")));
        assertThat(seatChange(" b12 ", 0L, null).label()).isEqualTo("B12");
    }

    @Test
    void aSeatCantBeMovedToAnotherRoom() {
        assertThat(violations(seatChange(null, 0L, 42))).containsOnly(
                entry("roomId", List.of("can't be changed: a seat stays in its room for life")));
    }

    // ---- Helpers ----

    /** Messages by property path; container elements are named as clients see them, {@code seats[1]}. */
    private static Map<String, List<String>> violations(Object request) {
        Set<ConstraintViolation<Object>> violations = validator.validate(request);
        return violations.stream().collect(Collectors.groupingBy(
                violation -> violation.getPropertyPath().toString().replace(".<list element>", ""),
                TreeMap::new,
                Collectors.mapping(ConstraintViolation::getMessage, Collectors.collectingAndThen(Collectors.toList(),
                        messages -> messages.stream().sorted().toList()))));
    }

    private static CreateRoomRequest room(String code) {
        return new CreateRoomRequest(code, "Room", 1, RoomType.GROUP, null, HOURS, null, null);
    }

    private static CreateRoomRequest named(String name) {
        return new CreateRoomRequest("G1", name, 1, RoomType.GROUP, null, HOURS, null, null);
    }

    private static CreateRoomRequest onFloor(int floor) {
        return new CreateRoomRequest("G1", "Room", floor, RoomType.GROUP, null, HOURS, null, null);
    }

    private static CreateRoomRequest described(String description) {
        return new CreateRoomRequest("G1", "Room", 1, RoomType.GROUP, description, HOURS, null, null);
    }

    private static CreateRoomRequest withHours(OpeningHours hours) {
        return new CreateRoomRequest("G1", "Room", 1, RoomType.GROUP, null, hours, null, null);
    }

    private static UpdateRoomRequest roomChange(String code, String name, Integer floor, String description,
            OpeningHours hours, Long version, Object active) {
        return new UpdateRoomRequest(code, name, floor, null, description, hours, null, version, active);
    }

    private static CreateSeatsRequest seats(String... labels) {
        return new CreateSeatsRequest(Arrays.stream(labels).map(RoomAdministrationRequestsTest::newSeat).toList());
    }

    private static CreateSeatsRequest.NewSeat newSeat(String label) {
        return new CreateSeatsRequest.NewSeat(label, null, null);
    }

    private static String[] numbered(int count) {
        List<String> labels = new ArrayList<>();
        for (int number = 1; number <= count; number++) {
            labels.add("S" + number);
        }
        return labels.toArray(String[]::new);
    }

    private static UpdateSeatRequest seatChange(String label, Long version, Object roomId) {
        return new UpdateSeatRequest(label, null, null, null, version, roomId);
    }
}

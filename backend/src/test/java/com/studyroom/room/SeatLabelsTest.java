package com.studyroom.room;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/** The order seats are listed in: labels as people read them, numbers compared by value. */
class SeatLabelsTest {

    @Test
    void numbersInALabelCompareByValueNotAsText() {
        assertThat(sorted("A10", "A2", "A1", "A12", "A9", "A11")).containsExactly("A1", "A2", "A9", "A10", "A11", "A12");
    }

    @Test
    void rowsComeFirstThenTheNumberWithinTheRow() {
        assertThat(sorted("B1", "A10", "B10", "A2", "B2")).containsExactly("A2", "A10", "B1", "B2", "B10");
    }

    @Test
    void zeroPaddedWorkstationsKeepTheirNumericOrder() {
        assertThat(sorted("PC10", "PC02", "PC14", "PC01", "PC09")).containsExactly("PC01", "PC02", "PC09", "PC10", "PC14");
    }

    @Test
    void equalNumbersWithLeadingZerosAreOrderedByLength() {
        assertThat(sorted("A01", "A2", "A001", "A1")).containsExactly("A1", "A01", "A001", "A2");
    }

    @Test
    void everyNumberInAHyphenatedLabelCounts() {
        assertThat(sorted("L10-A1", "L2-A10", "L2-B1", "L2-A9")).containsExactly("L2-A9", "L2-A10", "L2-B1", "L10-A1");
    }

    @Test
    void numbersLongerThanALongDoNotOverflow() {
        assertThat(sorted("A100000000000000000000", "A99999999999999999999", "A3"))
                .containsExactly("A3", "A99999999999999999999", "A100000000000000000000");
    }

    @Test
    void aLabelComesBeforeTheLabelsItIsTheStartOf() {
        assertThat(sorted("A12", "A", "A1", "A1-B")).containsExactly("A", "A1", "A1-B", "A12");
    }

    @Test
    void digitsComeBeforeLettersAtTheSamePosition() {
        assertThat(sorted("AB", "A1")).containsExactly("A1", "AB");
    }

    @Test
    void itIsATotalOrderConsistentWithEquals() {
        List<String> labels = List.of("A", "A1", "A01", "A001", "A2", "A10", "A1-B", "AB", "B1", "PC01", "PC1", "L2-A9", "L10-A1",
                "A99999999999999999999", "A100000000000000000000");
        for (String a : labels) {
            for (String b : labels) {
                int ab = SeatLabels.compare(a, b);
                assertThat(Integer.signum(ab)).as("%s vs %s", a, b).isEqualTo(-Integer.signum(SeatLabels.compare(b, a)));
                assertThat(ab == 0).as("%s vs %s", a, b).isEqualTo(a.equals(b));
                for (String c : labels) {
                    if (ab < 0 && SeatLabels.compare(b, c) < 0) {
                        assertThat(SeatLabels.compare(a, c)).as("%s < %s < %s", a, b, c).isNegative();
                    }
                }
            }
        }
    }

    private static List<String> sorted(String... labels) {
        List<String> list = new ArrayList<>(List.of(labels));
        list.sort(SeatLabels.NATURAL_ORDER);
        return list;
    }
}

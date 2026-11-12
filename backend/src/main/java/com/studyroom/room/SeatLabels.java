package com.studyroom.room;

import java.util.Comparator;

/**
 * The order seats are listed in: their labels as people read them, with numbers compared by value.
 * So {@code A2} comes before {@code A10}, which plain text order (the database's) puts first.
 *
 * <p>A label is compared run by run: a run of digits against a run of digits by numeric value,
 * anything else character by character. Two runs with the same value, such as {@code 1} and
 * {@code 01}, are ordered by length, so distinct labels never compare as equal. Numbers of any
 * length are compared without overflow.
 */
final class SeatLabels {

    static final Comparator<String> NATURAL_ORDER = SeatLabels::compare;

    private SeatLabels() {
    }

    static int compare(String a, String b) {
        int i = 0;
        int j = 0;
        while (i < a.length() && j < b.length()) {
            if (isDigit(a.charAt(i)) && isDigit(b.charAt(j))) {
                int endA = endOfDigits(a, i);
                int endB = endOfDigits(b, j);
                int numbers = compareNumbers(a, i, endA, b, j, endB);
                if (numbers != 0) {
                    return numbers;
                }
                i = endA;
                j = endB;
            } else {
                int characters = Character.compare(a.charAt(i), b.charAt(j));
                if (characters != 0) {
                    return characters;
                }
                i++;
                j++;
            }
        }
        // Everything compared so far is equal: the label with nothing left comes first.
        return Integer.compare(a.length() - i, b.length() - j);
    }

    /** Compares the digit runs a[startA, endA) and b[startB, endB) by value, then by length. */
    private static int compareNumbers(String a, int startA, int endA, String b, int startB, int endB) {
        int significantA = skipZeros(a, startA, endA);
        int significantB = skipZeros(b, startB, endB);
        int digits = Integer.compare(endA - significantA, endB - significantB);
        if (digits != 0) {
            return digits;   // more significant digits: the larger number
        }
        for (int k = 0; k < endA - significantA; k++) {
            int digit = Character.compare(a.charAt(significantA + k), b.charAt(significantB + k));
            if (digit != 0) {
                return digit;
            }
        }
        return Integer.compare(endA - startA, endB - startB);   // same value: fewer leading zeros first
    }

    private static int endOfDigits(String text, int start) {
        int end = start;
        while (end < text.length() && isDigit(text.charAt(end))) {
            end++;
        }
        return end;
    }

    private static int skipZeros(String text, int start, int end) {
        int position = start;
        while (position < end && text.charAt(position) == '0') {
            position++;
        }
        return position;
    }

    /** ASCII digits only, the only digits a label can contain. */
    private static boolean isDigit(char character) {
        return character >= '0' && character <= '9';
    }
}

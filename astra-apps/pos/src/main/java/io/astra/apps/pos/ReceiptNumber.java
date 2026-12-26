package io.astra.apps.pos;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.OptionalInt;
import java.util.regex.Pattern;

/**
 * The number printed on a receipt: the register, the business date of the shift and the device's counter,
 * {@code K1-261231-0042}. A sale that arrives after its shift was closed is kept as {@code K1-261231-0042-L}, and with
 * {@code -L2} and so on when that is taken, because the next shift may have used the printed number.
 */
final class ReceiptNumber {

    /**
     * How far a shift may count beyond its first counter. No till sells that much, so whatever is above comes from a
     * device that is wrong, and taking it would push the counters of every later shift of the day up with it.
     */
    static final int MOST_A_SHIFT = 100_000;

    /** One spelling for each number: filled up to four digits, and no zeros in front of longer ones. */
    private static final Pattern COUNTER = Pattern.compile("(?!0000)[0-9]{4}|[1-9][0-9]{4,8}");
    private static final Pattern LATE = Pattern.compile("-L([2-9]|[1-9][0-9]+)?$");
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("yyMMdd");

    private ReceiptNumber() { }

    /** What all numbers of a register on one business date start with. */
    static String start(String register, LocalDate businessDate) { return register + "-" + DAY.format(businessDate) + "-"; }

    /** What a late sale with the number {@code printed} is called, on the {@code attempt}th attempt from 1. */
    static String late(String printed, int attempt) { return printed + "-L" + (attempt == 1 ? "" : attempt); }

    /** The number that was printed, for one that a receipt is kept under. */
    static String printed(String number) { return number == null ? null : LATE.matcher(number).replaceFirst(""); }

    /** The counter in {@code number}; empty when it is no number that starts with {@code start}. */
    static OptionalInt counter(String number, String start) {
        if (number == null || !number.startsWith(start)) return OptionalInt.empty();
        String counter = number.substring(start.length());
        return COUNTER.matcher(counter).matches() ? OptionalInt.of(Integer.parseInt(counter)) : OptionalInt.empty();
    }
}

package io.astra.apps.pos;

import io.astra.spi.i18n.LocalizedException;
import io.astra.spi.i18n.Message;
import io.astra.spi.security.Caller;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Set;

/** Names and values that the documents of the point of sale share. */
final class Pos {

    static final String REGISTER = "PosRegister";
    static final String SHIFT = "PosShift";
    static final String SALE = "PosSale";
    static final String COST = "PosSaleCost";
    static final String SHIFT_REVIEW = "PosShiftReview";

    /** The tenant's only document of its kind; it says which account holds the value of a warehouse's stock. */
    static final String ACCOUNTS = "InventoryAccounts";
    static final String ACCOUNTS_NAME = "inventory-accounts";

    /** The rows that one Table field can hold. */
    static final int MAX_ROWS = 500;

    /** More receipts than one till can ring up in a day: one every four seconds, day and night. */
    static final int MOST_RECEIPTS = 20_000;

    private static final List<String> MANAGERS = List.of("store-manager", "admin");

    private Pos() { }

    /** The roles that may read PosSaleCost: the DocType's own permissions, which an app cannot ask for. */
    private static final Set<String> COST_READERS = Set.of("admin", "store-manager", "accountant");

    /**
     * Whether the caller may read what goods cost. {@code read: tools} lets others call a tool that calculates with costs, but
     * a figure over sales that they choose themselves tells them the cost of each item, so the tool has to hold it back.
     */
    static boolean readsCosts(Caller caller) { return caller.roles().stream().anyMatch(COST_READERS::contains); }

    /** An AI agent. What it drafts is marked, and it approves nothing, whatever other roles it was given. */
    static boolean isAgent(Caller caller) { return caller.isAgent(); }

    /** Refuses an AI agent what only a person may do, such as moving money or changing what customers pay. */
    static void requirePerson(Caller caller, String code) {
        if (caller.isAgent()) throw new LocalizedException(403, Message.of(code));
    }

    /** Whether the caller runs a store. Outside a request the system itself is at work, which nobody restricts. */
    static boolean manages(Caller caller) { return caller.userId() == null || MANAGERS.stream().anyMatch(caller.roles()::contains); }

    /** A device that works never sends more, and nobody may fill the database with one request. */
    static void checkLength(String field, Object text, int max, List<Message> errors) {
        if (text != null && text.toString().length() > max) errors.add(Message.of("pos.text.too-long", "field", field, "max", max));
    }

    static boolean blank(Object v) { return v == null || v.toString().isBlank(); }

    static boolean yes(Object v) { return v != null && "true".equals(v.toString()); }

    /** How a Datetime field keeps a moment. */
    static String text(ZonedDateTime moment) { return DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(moment.truncatedTo(ChronoUnit.SECONDS)); }

    /** Whether a master is in use: anything but an explicit no. */
    static boolean active(Object v) { return v == null || !"false".equals(v.toString()); }

    /** A Float or Currency value, which the kernel keeps as a number or as text that is one; null when it is empty. */
    static BigDecimal number(Object v) { return blank(v) ? null : new BigDecimal(v.toString().trim()); }

    /**
     * What the pieces after the first {@code before}, up to {@code upTo}, are worth of a whole that {@code of} pieces
     * share. Each part is the difference of two running totals, so however the pieces are divided into parts, all of them
     * together are exactly the whole, and never more on the way there.
     */
    static BigDecimal part(BigDecimal whole, int before, int upTo, int of, int decimals) {
        return share(whole, upTo, of, decimals).subtract(share(whole, before, of, decimals));
    }

    private static BigDecimal share(BigDecimal whole, int pieces, int of, int decimals) {
        return whole.multiply(BigDecimal.valueOf(pieces)).divide(BigDecimal.valueOf(of), decimals, RoundingMode.DOWN);
    }
}

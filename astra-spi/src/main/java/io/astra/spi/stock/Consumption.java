package io.astra.spi.stock;

import java.math.BigDecimal;
import java.util.List;
import java.util.Objects;

/**
 * What leaves the current tenant's stock when things are sold: a stocked item itself, or the ingredients in the active
 * recipe of one that is made to order.
 *
 * <p>A sale has already happened when this is asked, so nothing in the master data makes it fail: whatever cannot be
 * taken from stock is a {@link Gap} in the answer, and everything else is still taken. Recipes and items are read as
 * they are now. An item changed between this call and {@link StockLedger#post} can still make the ledger refuse the
 * voucher; asking again in a new transaction then gives an answer that fits.
 *
 * <p>Call it from a lifecycle hook, so that it reads inside the document's transaction. It does not check the caller's
 * permissions: a cashier may sell a drink without being allowed to see its recipe. The answer gives that recipe away, so
 * do not show it to somebody who may not read {@code Recipe}.
 */
public interface Consumption {

    /**
     * One sold line.
     *
     * @param row     identifies the line within its voucher, such as the {@code row_id} of a document's row
     * @param size    the size code sold, or null. Without a recipe for that size, the one without a size is used.
     * @param qty     how many were sold, above zero, in the item's stock unit
     * @param changes what the customer had changed, for each piece
     */
    record Line(String row, String item, String size, BigDecimal qty, List<Change> changes) {

        public Line {
            Objects.requireNonNull(row, "row");
            Objects.requireNonNull(item, "item");
            if (qty.signum() <= 0) throw new IllegalArgumentException("a sold quantity is above zero, not " + qty);
            changes = List.copyOf(changes);
        }
    }

    /**
     * An ingredient added to each piece of a line, or left out of it. One that the recipe of the line contains is wasted
     * at the same percentage as there, so leaving out the recipe's quantity leaves nothing. An item that is not stocked
     * stands for what its own recipe, the one without a size, is made of.
     *
     * @param qty  for one piece: above zero for more, below zero for less
     * @param unit the unit {@code qty} is in: the item's stock unit or another one the item lists
     */
    record Change(String item, BigDecimal qty, String unit) {

        public Change {
            Objects.requireNonNull(item, "item");
            Objects.requireNonNull(qty, "qty");
        }
    }

    /**
     * An item that leaves stock for a line; a line has at most one for each item.
     *
     * @param row  unique within the answer, and the same whenever the same lines meet the same recipes; made of the line's
     *             own row and a short number, so it is hardly longer
     * @param line the {@link Line#row} it belongs to
     * @param qty  above zero, in {@code unit}, rounded half up to the six decimals of the stock ledger
     * @param unit the item's stock unit
     */
    record Use(String row, String line, String item, BigDecimal qty, String unit) {

        public StockLedger.Movement issuedFrom(String warehouse) {
            return StockLedger.Movement.issued(row, item, warehouse, qty, unit);
        }
    }

    /** Why something was not taken from stock. */
    enum Reason {
        /** There is no such item. */
        UNKNOWN_ITEM,
        /** The item is neither kept in stock nor has an active recipe for the size sold. */
        NO_RECIPE,
        /** An ingredient of a recipe is no longer kept in stock. */
        NOT_STOCKED,
        /** The item does not list the unit, or no longer does. */
        UNKNOWN_UNIT,
        /** The quantity is above zero but rounds to nothing, or is more than the stock ledger can hold. */
        OUT_OF_RANGE
    }

    /**
     * Something a line should have taken from stock and did not.
     *
     * @param line the {@link Line#row} it belongs to
     * @param item the item sold, the changed one or the ingredient, whichever the reason is about
     */
    record Gap(String line, String item, Reason reason) { }

    /** Both in the order of the lines. A line from which everything was left out has neither uses nor gaps. */
    record Result(List<Use> uses, List<Gap> gaps) { }

    /**
     * What the lines take from stock. Each item and the recipes of each item are read once, however many lines use them.
     *
     * @throws IllegalArgumentException when two lines have the same {@code row}
     */
    Result of(List<Line> lines);
}

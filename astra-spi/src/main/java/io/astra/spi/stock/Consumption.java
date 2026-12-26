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
 * they are now.
 *
 * <p><b>Order.</b> Call it from a lifecycle hook, so that it reads inside the document's transaction, and before
 * {@link StockLedger#post}: the ledger holds its locks until the transaction ends, and reading recipes in between would
 * keep other sales of the same ingredients waiting longer.
 *
 * <p><b>The ledger can still refuse the voucher.</b> When an item was changed between this call and the posting, asking
 * again in a new transaction gives an answer that fits. When a balance would become larger than the ledger can keep
 * ({@code stock.balance.out-of-range}), trying again does not help: somebody has to correct the stock first.
 *
 * <p><b>Secrecy.</b> The caller's permissions are not checked: a cashier may sell a drink without being allowed to see its
 * recipe. The answer gives that recipe away, and so does a refusal of the ledger, which names the ingredient. Show
 * neither to somebody who may not read {@code Recipe}; a sale replaces the ledger's message with one of its own.
 */
public interface Consumption {

    /**
     * One sold line.
     *
     * @param row     identifies the line within its voucher, such as the {@code row_id} of a document's row
     * @param size    the size code sold, or null. Without a recipe for that size, the one without a size is used. Upper
     *                and lower case are the same size, and so are the ways Unicode can write one letter.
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
     * What the customer had changed about each piece of a line, in one of two ways: a share of what the recipe of the sold
     * item asks for ({@link #toShare}), or a quantity more or less ({@link #by}).
     *
     * <p>The order in which changes are listed does not matter. First the shares are applied to the drink's own quantity
     * of an ingredient, then the quantities taken away, down to nothing at the least. Whatever is added comes on top and
     * is never reduced: "no sugar" with a topping that contains sugar leaves the sugar of the topping. So a quantity taken
     * away does not undo one that was added; a customer who changes their mind has the addition dropped from the list.
     *
     * @param qty   for {@link #by}, else null
     * @param unit  for {@link #by}: the unit {@code qty} is in
     * @param share for {@link #toShare}, else null
     */
    record Change(String item, BigDecimal qty, String unit, BigDecimal share) {

        public Change {
            Objects.requireNonNull(item, "item");
            if ((qty == null) == (share == null)) throw new IllegalArgumentException("a change has either a quantity or a share");
            if (share != null && share.signum() < 0) throw new IllegalArgumentException("a share is not below zero: " + share);
        }

        /**
         * Sets an ingredient to a share of what the recipe asks for, whichever size was sold: 0 for none, 0.5 for half,
         * 1.5 for half as much again. Several shares of one ingredient are multiplied. An ingredient that the recipe does
         * not contain is left alone, so that "no sugar" can be offered for every drink.
         */
        public static Change toShare(String ingredient, BigDecimal share) {
            return new Change(ingredient, null, null, Objects.requireNonNull(share, "share"));
        }

        /**
         * Adds a quantity to each piece, or with one below zero takes it away. An ingredient that the recipe of the sold
         * item contains is wasted at the same percentage as there. An item that is not stocked stands for what its own
         * recipe, the one without a size, is made of.
         *
         * @param unit the item's stock unit or another one the item lists
         */
        public static Change by(String item, BigDecimal qty, String unit) {
            return new Change(item, Objects.requireNonNull(qty, "qty"), unit, null);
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
        /** The item is neither kept in stock nor has an active recipe for any size. It may be meant so: nobody tracks it. */
        NO_RECIPE,
        /** The item has active recipes, but none for the size sold and none without a size. */
        NO_RECIPE_FOR_SIZE,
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

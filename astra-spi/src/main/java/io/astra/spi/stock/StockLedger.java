package io.astra.spi.stock;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Quantity and value of the current tenant's items per warehouse, in an append-only ledger. Called from lifecycle hooks,
 * a posting joins the triggering document's transaction: the document and its movements commit together. Rows are never
 * changed; {@link #reverse} posts mirror rows instead.
 *
 * <p><b>Amounts.</b> Quantities are in the item's stock unit with six decimals, rates (the value of one stock unit) have
 * six. Values are in the tenant's base currency, rounded to what it can pay (whole đồng, or cents) when they are posted
 * here, so the {@link io.astra.spi.ledger.GeneralLedger} carries exactly the same amounts and never rounds them again.
 * Everything is rounded half up. The value is what counts: the rate of an issue is its value divided by its quantity,
 * rounded for reading. A quantity worth less than half the smallest amount costs nothing; its value stays with the goods
 * left.
 *
 * <p><b>Cost.</b> Moving average per item and warehouse:
 * <ul>
 *   <li>A receipt adds its own value.</li>
 *   <li>An issue takes value in proportion to quantity: {@code value × issued ÷ in stock}. What rounding leaves over stays
 *       with the goods in stock, and whoever issues the last of them takes all the value that is left.</li>
 *   <li>An issue of more than there is empties the stock at its value; the rest is costed at the last known rate, or at
 *       zero when none is known. The balance is then below zero in quantity and value.</li>
 *   <li>The last known rate is that of the latest purchase ({@link Movement#received}, {@link Movement#purchased}) at a
 *       rate above zero; free goods say nothing about what the item costs. Goods returned or transferred
 *       in bring a cost from the past, so they tell a rate only while no purchase has: the first one that cost
 *       anything counts. Reversed receipts do not count.</li>
 *   <li>A receipt into such a balance settles the shortage first. What was short was costed at a guess, and the
 *       difference from what it really cost is posted as a {@link Kind#REVALUATION}. The goods left over are worth what
 *       this receipt paid for them; a shortage left over keeps its estimate, in proportion.</li>
 *   <li>A count ({@link Movement#counted}) moves the difference from the balance. Goods missing leave like an issue. Goods
 *       found are worth the average of the goods they are found with, or the last known rate when there are none or they
 *       are worth nothing, or zero when no rate is known. Counted after a shortage, the shortage is taken back at the
 *       value it was estimated at, and only the goods counted are worth something.</li>
 * </ul>
 *
 * <p>After every posting the rows of an item and warehouse add up to its balance, in quantity and in value; no stock has
 * no value; and quantity and value are never on opposite sides of zero. Every change of value is returned to the caller,
 * so stock and the inventory account stay equal when the caller posts what it is given.
 *
 * <p><b>Order.</b> A document posts its stock first and the general ledger after it, and posts every row it was given
 * exactly once. Cancelling keeps that order: {@link #reverse} here, then reverse the voucher in the general ledger, then
 * post there the {@link Kind#REVALUATION} rows that {@code reverse} returned. Posted before, they would be reversed too.
 *
 * <p><b>Accounts.</b> Whoever posts stock and its value takes three things, in this order: first the tenant's document
 * {@code InventoryAccounts} named {@code inventory-accounts}, held with {@link io.astra.spi.doc.DocumentService#lock} as
 * {@code SHARED} and read after that, then the stock here, then the general ledger. It says which account holds the value
 * of a warehouse, and whoever changes it holds it {@code EXCLUSIVE}: a posting that did not hold it could put the value on
 * an account that the warehouse has just left. The same goes for a reversal, and for any other posting that uses one of
 * the accounts named there. Nothing but the value of stock is posted to an inventory account. Taken in another order, two
 * transactions can deadlock.
 *
 * <p>Movements are valued in the order they are posted. One with an earlier date than the last movement is recorded with
 * its date and does not change the cost of anything posted before it.
 *
 * <p>A voucher posts once, with all its movements. One call per transaction never deadlocks with another. A transaction
 * that makes several, such as posting two vouchers, or asking {@link #hasMoved} of an item it has already posted, can meet
 * a deadlock with another such transaction; PostgreSQL then ends one of the two.
 */
public interface StockLedger {

    /** Why a row is in the ledger. */
    enum Kind {
        /** Goods came in or went out. */
        MOVEMENT,
        /** The value of the stock was corrected; no goods moved. */
        REVALUATION,
        /** A row of the voucher was taken back. */
        REVERSAL
    }

    /** What a movement is, which decides where its value comes from. */
    enum Reason {
        /** Goods bought: they cost their {@code rate} or {@code value}, which tells the last known rate. */
        PURCHASE,
        /** Goods in for a {@code value} that is no price of today. */
        RETURN,
        /** Goods in from another warehouse, at the cost of the row {@code costOf}. */
        TRANSFER,
        /** Goods out. */
        ISSUE,
        /** Goods counted: the ledger works out what came in or went out. */
        COUNT
    }

    /**
     * Goods into or out of one warehouse, or counted there. Use the factories: they take quantities above zero (a count
     * may be zero), and a receipt says what it cost in exactly one way.
     *
     * @param row    identifies the movement within its voucher, such as the {@code row_id} of a document's row
     * @param qty    above zero for a receipt, below zero for an issue; for a count, all that is there
     * @param unit   the unit {@code qty} is in. It must be the item's stock unit: a quantity converted just before
     *               somebody changed that unit is refused instead of being read in the new one.
     * @param rate   for a receipt: what one stock unit cost
     * @param value  for a receipt: what all of it cost
     * @param costOf for a receipt: the earlier row of this voucher that took the same goods out of another warehouse
     */
    record Movement(Reason reason, String row, String item, String warehouse, BigDecimal qty, String unit, BigDecimal rate, BigDecimal value, String costOf) {

        public Movement {
            Objects.requireNonNull(row, "row");
            Objects.requireNonNull(qty, "qty");
            boolean fits = switch (reason) {
                case PURCHASE -> (rate == null) != (value == null) && costOf == null;
                case RETURN -> rate == null && value != null && costOf == null;
                case TRANSFER -> rate == null && value == null && costOf != null;
                case ISSUE, COUNT -> rate == null && value == null && costOf == null;
            };
            if (!fits) throw new IllegalArgumentException("a receipt has one of rate, value and costOf, by its reason; nothing else has any");
        }

        /** Goods bought: in at a cost per stock unit, which becomes the last known rate unless it is zero. */
        public static Movement received(String row, String item, String warehouse, BigDecimal qty, String unit, BigDecimal rate) {
            return new Movement(Reason.PURCHASE, row, item, warehouse, qty, unit, Objects.requireNonNull(rate, "rate"), null, null);
        }

        /**
         * Goods bought for a total, such as a supplier's line: posted as exactly that amount, also when it does not divide
         * evenly into the quantity. The rate it comes to becomes the last known one unless it is zero.
         */
        public static Movement purchased(String row, String item, String warehouse, BigDecimal qty, String unit, BigDecimal value) {
            return new Movement(Reason.PURCHASE, row, item, warehouse, qty, unit, null, Objects.requireNonNull(value, "value"), null);
        }

        /** Goods in at a total cost that is no price of today, such as goods returned at exactly the value they left with. */
        public static Movement receivedFor(String row, String item, String warehouse, BigDecimal qty, String unit, BigDecimal value) {
            return new Movement(Reason.RETURN, row, item, warehouse, qty, unit, null, Objects.requireNonNull(value, "value"), null);
        }

        /** The other half of a transfer: brings in all that {@code issuedRow}, earlier in this voucher, took out, at its cost. */
        public static Movement transferred(String row, String item, String warehouse, BigDecimal qty, String unit, String issuedRow) {
            return new Movement(Reason.TRANSFER, row, item, warehouse, qty, unit, null, null, Objects.requireNonNull(issuedRow, "issuedRow"));
        }

        /** Goods out; the ledger says what they cost. */
        public static Movement issued(String row, String item, String warehouse, BigDecimal qty, String unit) {
            return new Movement(Reason.ISSUE, row, item, warehouse, qty.negate(), unit, null, null, null);
        }

        /**
         * What was counted, zero included. The difference is taken from the balance when it is posted, while nobody else
         * can post the item there, so a sale just before it is neither lost nor counted twice. Without a difference there
         * is no row in the ledger and none is returned.
         */
        public static Movement counted(String row, String item, String warehouse, BigDecimal qty, String unit) {
            return new Movement(Reason.COUNT, row, item, warehouse, qty, unit, null, null, null);
        }

        public boolean receipt() { return reason == Reason.PURCHASE || reason == Reason.RETURN || reason == Reason.TRANSFER; }
    }

    /**
     * One row as posted. {@code qty} and {@code value} are above zero when stock grew and below when it shrank, so the
     * cost of goods sold is the negated value of an issue.
     *
     * @param row  the voucher row that caused it; a revaluation carries the row that brought it to light
     * @param rate null for a revaluation, which has a value and no quantity
     */
    record Posted(String row, String item, String warehouse, Kind kind, BigDecimal qty, BigDecimal rate, BigDecimal value) { }

    /** @param lastRate the rate an issue below zero is costed at; null while none is known */
    record Balance(String item, String warehouse, BigDecimal qty, BigDecimal value, BigDecimal lastRate) { }

    /**
     * Posts all movements of a voucher, in the order given. Refuses the whole voucher when it was posted before, when an
     * item is unknown, not kept in stock or measured in another unit, or when a warehouse is unknown or not active. It
     * does not refuse to go below zero.
     *
     * @param postingDate from ten years before to one year after the business date of today
     *
     * @return the movements in order, each followed by the revaluation it caused, if any; a count that found what the
     *         ledger has is left out
     */
    List<Posted> post(String voucherType, String voucherNo, LocalDate postingDate, List<Movement> movements);

    /**
     * Takes back every row of a voucher at the value it was posted with, dated today; refuses a voucher already reversed.
     * A voucher that moved nothing is left alone.
     *
     * <p>The {@link Kind#REVERSAL} rows returned add up to the exact opposite of what {@link #post} returned, which is
     * what reversing the voucher in the general ledger takes back too. When the goods were meanwhile used at another
     * average, the value left can fit the quantity left no more: value without goods, goods without value, one of them
     * below zero and the other above, or an average of the goods left that is more than twice the last known rate or less
     * than half of it. The value is then corrected to the quantity at the last known rate, and the difference returned as
     * {@link Kind#REVALUATION}. An average that was that far from the rate before, and that the reversal has not at least
     * doubled or halved, is left alone. The caller posts the corrections in addition, <em>after</em> it reversed the
     * voucher in the general ledger.
     */
    List<Posted> reverse(String voucherType, String voucherNo);

    /** What is in stock; zero for an item that never moved there. Permissions are the caller's to check, as for all of this interface. */
    Balance balance(String item, String warehouse);

    /** Every item that ever moved in the warehouse, by item. */
    List<Balance> balances(String warehouse);

    /** The warehouses where some item has a balance, above or below zero. It waits for no open posting and sees none. */
    List<String> warehousesInStock();

    /**
     * When each of these vouchers was posted, by its number; one that posted nothing is left out. A reversal does not count: a
     * cancelled document says when it was cancelled, and only the ledger still knows when its goods had moved.
     */
    Map<String, Instant> postedAt(String voucherType, Collection<String> voucherNos);

    /**
     * Whether the item has ever moved, reversed movements included. Until this transaction ends no other one can post the
     * item, so whoever is told no can still change what its quantities mean.
     */
    boolean hasMoved(String item);

    /** Whether any warehouse has a balance of the item, above or below zero. Holds off postings like {@link #hasMoved}. */
    boolean inStock(String item);
}

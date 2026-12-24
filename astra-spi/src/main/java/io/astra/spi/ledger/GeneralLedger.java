package io.astra.spi.ledger;

import io.astra.spi.money.Money;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Currency;
import java.util.List;

/**
 * Double-entry postings to the append-only ledger of the current tenant. Called from lifecycle hooks,
 * a posting joins the triggering document's transaction: the voucher and its entries commit together.
 * Entries are never changed; {@link #reverse} posts mirror entries instead.
 *
 * <p>The books are kept in the tenant's base currency. A voucher in another currency keeps its own amounts on every
 * entry next to the base ones and the rate between them. It balances in both: what rounding each entry leaves over is
 * added to the largest entry of the smaller side.
 *
 * <p>A document that moves stock as well posts to, or reverses in, the {@link io.astra.spi.stock.StockLedger} first and
 * here after it. Two transactions that use the ledgers in opposite orders can deadlock.
 */
public interface GeneralLedger {

    /**
     * One line of a voucher: exactly one of {@code debit} and {@code credit} is positive. {@code currency} is what the
     * amounts are in, null for the tenant's base currency.
     */
    record Entry(String account, String party, BigDecimal debit, BigDecimal credit, Currency currency) {

        /** Amounts in the tenant's base currency. */
        public Entry(String account, String party, BigDecimal debit, BigDecimal credit) {
            this(account, party, debit, credit, null);
        }

        public static Entry debit(String account, String party, BigDecimal amount) {
            return new Entry(account, party, amount, BigDecimal.ZERO);
        }

        public static Entry credit(String account, String party, BigDecimal amount) {
            return new Entry(account, party, BigDecimal.ZERO, amount);
        }

        public static Entry debit(String account, String party, Money amount) {
            return new Entry(account, party, amount.amount(), BigDecimal.ZERO, amount.currency());
        }

        public static Entry credit(String account, String party, Money amount) {
            return new Entry(account, party, BigDecimal.ZERO, amount.amount(), amount.currency());
        }
    }

    /**
     * Posts a balanced voucher (total debit = total credit); zero-amount lines are skipped. All entries are in one
     * currency; another one than the base currency is converted at the rate of {@code postingDate}.
     *
     * @param postingDate from ten years before to one year after the business date of today
     */
    void post(String voucherType, String voucherNo, LocalDate postingDate, List<Entry> entries, String remarks);

    /**
     * Posts a voucher in {@code currency} at an agreed rate: how many units of the base currency one unit of
     * {@code currency} is worth, or null for the tenant's rate of {@code postingDate}.
     *
     * @param postingDate from ten years before to one year after the business date of today
     */
    void post(String voucherType, String voucherNo, LocalDate postingDate, Currency currency, BigDecimal exchangeRate,
              List<Entry> entries, String remarks);

    /**
     * Posts the mirror of every entry of a voucher, dated today, at the voucher's own exchange rate so that both of its
     * amounts return to zero; refuses a voucher already reversed.
     */
    void reverse(String voucherType, String voucherNo);

    /** Debit minus credit of an account in the base currency, optionally for one party. */
    BigDecimal balance(String account, String party);

    /** Debit minus credit of the entries made in {@code currency}, in that currency. */
    BigDecimal balance(String account, String party, Currency currency);
}

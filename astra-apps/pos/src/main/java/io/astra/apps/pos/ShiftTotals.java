package io.astra.apps.pos;

import io.astra.spi.ledger.GeneralLedger.Entry;

import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * What receipts add up to, and the voucher that says so in the general ledger. All amounts are taken as the receipts and
 * the stock ledger rounded them; nothing is calculated or rounded here again, so the voucher balances exactly.
 *
 * @param sales        how many sales there were
 * @param salesTotal   what they came to, VAT included
 * @param returns      how many returns
 * @param returnsTotal what was given back for them, VAT included
 * @param tax          VAT in the sales, less that in the returns
 * @param cash         cash taken, less cash given back
 * @param bank         transfers received, less those sent back
 * @param inventory    by inventory account, what the stock gained; below zero what it lost
 */
record ShiftTotals(int sales, BigDecimal salesTotal, int returns, BigDecimal returnsTotal, BigDecimal tax, BigDecimal cash, BigDecimal bank,
                   Map<String, BigDecimal> inventory) {

    /** One receipt; every amount is zero or above, in a return as well. */
    record Receipt(boolean isReturn, BigDecimal total, BigDecimal tax, BigDecimal cash, BigDecimal bank) { }

    /** @param value what the stock on {@code account} gained by one receipt; below zero what it lost */
    record Cost(String account, BigDecimal value) { }

    /** The accounts of a voucher. */
    record Accounts(String cash, String bank, String revenue, String vat, String shortage, String surplus, String costOfGoodsSold) { }

    static ShiftTotals of(List<Receipt> receipts, List<Cost> costs) {
        int sales = 0;
        int returns = 0;
        BigDecimal sold = BigDecimal.ZERO;
        BigDecimal returned = BigDecimal.ZERO;
        BigDecimal tax = BigDecimal.ZERO;
        BigDecimal cash = BigDecimal.ZERO;
        BigDecimal bank = BigDecimal.ZERO;
        for (Receipt r : receipts) {
            if (r.isReturn()) {
                returns++;
                returned = returned.add(r.total());
                tax = tax.subtract(r.tax());
                cash = cash.subtract(r.cash());
                bank = bank.subtract(r.bank());
            } else {
                sales++;
                sold = sold.add(r.total());
                tax = tax.add(r.tax());
                cash = cash.add(r.cash());
                bank = bank.add(r.bank());
            }
        }
        Map<String, BigDecimal> inventory = new TreeMap<>();
        for (Cost c : costs) inventory.merge(c.account(), c.value(), BigDecimal::add);
        return new ShiftTotals(sales, sold, returns, returned, tax, cash, bank, inventory);
    }

    /** What should be in the drawer that began with {@code opening}. */
    BigDecimal expectedCash(BigDecimal opening) { return opening.add(cash); }

    /**
     * Debit what was paid, credit revenue and VAT, debit the cost of the goods and credit the stock they came from. An
     * amount that turned negative, as when more was given back than sold, is on the other side.
     *
     * @param difference counted cash less expected cash. The cash account follows the count, and the difference is a
     *                   shortage or a surplus.
     */
    List<Entry> voucher(Accounts accounts, BigDecimal difference) {
        Map<String, BigDecimal> balances = new LinkedHashMap<>();   // debit less credit
        add(balances, accounts.cash(), cash.add(difference));
        add(balances, accounts.bank(), bank);
        add(balances, difference.signum() < 0 ? accounts.shortage() : accounts.surplus(), difference.negate());
        add(balances, accounts.revenue(), salesTotal.subtract(returnsTotal).subtract(tax).negate());
        add(balances, accounts.vat(), tax.negate());
        inventory.forEach((account, value) -> {
            add(balances, accounts.costOfGoodsSold(), value.negate());
            add(balances, account, value);
        });
        return balances.entrySet().stream().filter(e -> e.getValue().signum() != 0)
                .map(e -> e.getValue().signum() > 0 ? Entry.debit(e.getKey(), null, e.getValue()) : Entry.credit(e.getKey(), null, e.getValue().negate())).toList();
    }

    private static void add(Map<String, BigDecimal> balances, String account, BigDecimal amount) { balances.merge(account, amount, BigDecimal::add); }
}

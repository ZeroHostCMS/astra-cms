package io.astra.apps.pos;

import io.astra.spi.doc.DocValidationException;
import io.astra.spi.doc.Document;
import io.astra.spi.doc.DocumentService;
import io.astra.spi.doc.DocumentService.Selection;
import io.astra.spi.i18n.Message;
import io.astra.spi.i18n.Messages;
import io.astra.spi.ledger.GeneralLedger;
import io.astra.spi.tenant.TenantProfile;
import io.astra.spi.time.BusinessClock;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Writes receipts to the general ledger: all of a shift in one voucher when it closes, and a sale that arrives after that
 * in a voucher of its own. The caller holds InventoryAccounts and has the shift alone, so nobody adds a receipt meanwhile.
 */
@ApplicationScoped
class ShiftPosting {

    @Inject DocumentService docs;
    @Inject GeneralLedger ledger;
    @Inject Messages messages;
    @Inject TenantProfile tenant;
    @Inject BusinessClock clock;

    /** How many receipts of the shift are submitted by now, sales and returns; at most one more than a shift can be closed with. */
    int receipts(String shift) {
        return docs.findTogether(List.of(new Selection(Pos.SALE, Map.of("shift", shift, "docstatus", "1"), List.of(), Pos.MOST_RECEIPTS + 1))).getFirst().size();
    }

    /** Closes the books of a shift whose cash was counted, and fills in what they say. */
    void close(Document shift, boolean mayAcceptAnyDifference) {
        Document accounts = accounts();
        // At one moment: the receipts and what they cost belong together. One more than allowed tells a list that was cut off.
        List<List<Document>> read = docs.findTogether(List.of(
                new Selection(Pos.SALE, Map.of("shift", shift.name(), "docstatus", "1"), List.of("kind", "total", "tax", "payments", "price_check", "time_differs"), Pos.MOST_RECEIPTS + 1),
                new Selection(Pos.COST, Map.of("shift", shift.name()), List.of("stock_check", "value", "account"), Pos.MOST_RECEIPTS + 1),
                new Selection(Pos.SALE, Map.of("shift", shift.name(), "docstatus", "0"), List.of("kind", "payments"), Pos.MOST_RECEIPTS)));
        List<Document> receipts = read.get(0);
        List<Document> costs = read.get(1);
        if (receipts.size() > Pos.MOST_RECEIPTS || costs.size() > Pos.MOST_RECEIPTS) {
            throw DocValidationException.of("pos.shift.too-many-receipts", "shift", shift.name(), "max", Pos.MOST_RECEIPTS);
        }
        // Before anything is said about the difference, and to managers as well: the amount belongs to other receipts.
        if (Pos.blank(shift.get("counted_receipts")) || Pos.number(shift.get("counted_receipts")).intValueExact() != receipts.size()) {
            throw DocValidationException.of("pos.shift.receipts-after-count", "field", "counted_cash");
        }
        // Every submitted receipt has written its cost. With one missing, the voucher would be wrong and nobody would know.
        if (receipts.size() != costs.size()) throw DocValidationException.of("pos.shift.costs-differ", "shift", shift.name());

        ShiftTotals totals = ShiftTotals.of(receipts.stream().map(ShiftPosting::receipt).toList(),
                costs.stream().filter(c -> !Pos.blank(c.get("account"))).map(c -> new ShiftTotals.Cost(c.getString("account"), amount(c.get("value")))).toList());
        BigDecimal expected = totals.expectedCash(amount(shift.get("opening_cash")));
        BigDecimal difference = amount(shift.get("counted_cash")).subtract(expected);
        if (!mayAcceptAnyDifference && difference.abs().compareTo(limit(accounts, shift.getString("store"))) > 0) {
            throw DocValidationException.of("pos.shift.difference-too-large");   // not by how much, or counting again would be guessing
        }
        long open = costs.stream().filter(ShiftPosting::stockOpen).count();
        long withoutRecipe = costs.stream().filter(ShiftPosting::withoutRecipe).count();   // a shop may work like that every day, and a mark that is always there hides the others
        // A return without payments only shows a manager what would be given back. With them, money may have left the drawer.
        long drafts = read.get(2).stream().filter(d -> !PosSaleHook.isReturn(d) || !d.rows("payments").isEmpty()).count();
        long prices = receipts.stream().filter(ShiftPosting::priceToCheck).count();
        long times = receipts.stream().filter(ShiftPosting::timeToCheck).count();
        shift.set("expected_cash", expected).set("cash_difference", difference)
                .set("sales_count", totals.sales()).set("sales_total", totals.salesTotal())
                .set("returns_count", totals.returns()).set("returns_total", totals.returnsTotal())
                .set("cash_total", totals.cash()).set("vietqr_total", totals.bank())
                .set("stock_open", open).set("without_recipe", withoutRecipe).set("drafts", drafts).set("prices_to_check", prices).set("times_to_check", times)
                .set("needs_review", open > 0 || drafts > 0 || prices > 0 || times > 0);
        post(shift, LocalDate.parse(shift.getString("business_date")), totals.voucher(used(accounts), difference),
                Message.of("pos.ledger.shift", "shift", shift.name(), "register", shift.getString("register")));
    }

    /**
     * Posts one sale that arrived after its shift was closed, dated today like its stock. The shift keeps its figures and
     * counts the sale beside them: its cash was in the drawer when it was counted, and most likely booked as a surplus.
     * A sale made after closing is counted apart, because nobody counted its cash.
     */
    void late(Document sale, Document shift, ShiftTotals.Cost cost) {
        Document accounts = accounts();
        ShiftTotals.Receipt receipt = receipt(sale);
        ShiftTotals totals = ShiftTotals.of(List.of(receipt), cost == null ? List.of() : List.of(cost));
        post(sale, clock.today(), totals.voucher(used(accounts), BigDecimal.ZERO),
                Message.of("pos.ledger.late", "receipt", sale.getString("receipt_number"), "shift", shift.name()));
        Map<String, Object> review = new LinkedHashMap<>();
        String kind = Pos.yes(sale.get("after_closing")) ? "after_" : "late_";
        review.put(kind + "sales", amount(shift.get(kind + "sales")).intValueExact() + 1);
        review.put(kind + "total", amount(shift.get(kind + "total")).add(receipt.total()));
        review.put(kind + "cash", amount(shift.get(kind + "cash")).add(receipt.cash()));
        if (priceToCheck(sale)) review.put("prices_to_check", amount(shift.get("prices_to_check")).intValueExact() + 1);
        if (timeToCheck(sale)) review.put("times_to_check", amount(shift.get("times_to_check")).intValueExact() + 1);
        review.put("needs_review", true);
        docs.updateSystemFields(Pos.SHIFT, shift.name(), shift.version(), review).orElseThrow();   // the caller has it alone
    }

    /** Whether the price of a sale was not found to be right. Returns are priced by the server and have no such check. */
    static boolean priceToCheck(Document receipt) { return !Pos.blank(receipt.get("price_check")) && !"OK".equals(receipt.getString("price_check")); }

    /** Whether a receipt should have taken something from stock, or brought it back, and did not. */
    static boolean stockOpen(Document cost) { return !"Complete".equals(cost.getString("stock_check")) && !withoutRecipe(cost); }

    /** Whether all that a receipt did not take is goods that are neither kept in stock nor have a recipe. */
    static boolean withoutRecipe(Document cost) { return SaleStock.UNTRACKED.equals(cost.getString("stock_check")); }

    static boolean timeToCheck(Document receipt) { return Pos.yes(receipt.get("time_differs")); }

    private void post(Document doc, LocalDate date, List<GeneralLedger.Entry> entries, Message remarks) {
        ledger.post(doc.doctype(), doc.name(), date, entries, messages.text(remarks, tenant.defaultLocale()));
    }

    private Document accounts() {
        return docs.get(PosAccountsHook.DOCTYPE, PosAccountsHook.NAME).orElseThrow(() -> DocValidationException.of("pos.shift.pos-accounts-missing"));
    }

    private ShiftTotals.Accounts used(Document accounts) {
        Document inventory = docs.get(Pos.ACCOUNTS, Pos.ACCOUNTS_NAME).orElseThrow();
        return new ShiftTotals.Accounts(accounts.getString("cash"), accounts.getString("bank"), accounts.getString("revenue"), accounts.getString("vat_payable"),
                accounts.getString("cash_shortage"), accounts.getString("cash_surplus"), inventory.getString("cost_of_goods_sold"));
    }

    private static BigDecimal limit(Document accounts, String store) {
        return accounts.rows("stores").stream().filter(r -> store.equals(r.getString("store"))).findFirst().map(r -> amount(r.get("difference_limit")))
                .orElseGet(() -> amount(accounts.get("difference_limit")));
    }

    static ShiftTotals.Receipt receipt(Document sale) {
        BigDecimal cash = BigDecimal.ZERO;
        BigDecimal bank = BigDecimal.ZERO;
        for (Document.Row p : sale.rows("payments")) {
            if (SaleForm.CASH.equals(p.getString("method"))) cash = cash.add(amount(p.get("amount")));
            else bank = bank.add(amount(p.get("amount")));
        }
        return new ShiftTotals.Receipt(PosSaleHook.isReturn(sale), amount(sale.get("total")), amount(sale.get("tax")), cash, bank);
    }

    private static BigDecimal amount(Object value) { return Pos.blank(value) ? BigDecimal.ZERO : Pos.number(value); }
}

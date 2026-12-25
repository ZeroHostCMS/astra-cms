package io.astra.apps.stock;

import io.astra.apps.stock.StockDocuments.Line;
import io.astra.apps.stock.StockDocuments.Voucher;
import io.astra.spi.doc.DocValidationException;
import io.astra.spi.doc.Document;
import io.astra.spi.hook.DocLifecycleHook;
import io.astra.spi.i18n.Message;
import io.astra.spi.stock.StockLedger;
import io.astra.spi.stock.StockLedger.Balance;
import io.astra.spi.stock.StockLedger.Movement;
import io.astra.spi.stock.StockLedger.Posted;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Currency;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

/** A stock count. What a draft shows as expected is for the people counting; what is posted the stock ledger works out itself. */
@ApplicationScoped
public class StockCountHook implements DocLifecycleHook {

    static final String DOCTYPE = "StockCount";

    @Inject StockDocuments documents;
    @Inject StockLedger stock;

    @Override
    public String doctype() { return DOCTYPE; }

    /**
     * All that was counted of one item: the sum of its rows, each in another unit.
     *
     * @param first  the row that shows what was expected and posted, and names the movement
     * @param others the item's further rows, which only say what was counted
     */
    private record Counted(Line first, List<Line> others, BigDecimal total) {

        Counted plus(Line line) {
            return new Counted(first, Stream.concat(others.stream(), Stream.of(line)).toList(), total.add(line.stockQty()));
        }
    }

    @Override
    public void beforeSave(Document count) {
        List<Counted> items = check(count);
        Map<String, BigDecimal> inStock = new HashMap<>();
        for (Balance b : stock.balances(count.getString("warehouse"))) inStock.put(b.item(), b.qty());
        for (Counted c : items) show(c, c.total().subtract(inStock.getOrDefault(c.first().item(), BigDecimal.ZERO)), null);
    }

    @Override
    public void onSubmit(Document count) {
        List<Counted> items = check(count);
        InventoryAccounts accounts = documents.accounts();
        Currency currency = documents.currency();
        LocalDate date = documents.today(count);   // the difference is that of this moment, so no other day would be true
        String warehouse = count.getString("warehouse");
        String inventory = accounts.of(warehouse);
        Map<String, Posted> posted = new HashMap<>();
        Voucher voucher = new Voucher();
        for (Posted p : stock.post(DOCTYPE, count.name(), date,
                items.stream().map(c -> Movement.counted(c.first().row().id(), c.first().item(), warehouse, c.total(), c.first().unit())).toList())) {
            posted.put(p.row(), p);
            voucher.move(inventory, p.qty().signum() > 0 ? accounts.countSurplus() : accounts.countShortage(), p.value());
        }
        for (Counted c : items) {
            Posted p = posted.get(c.first().row().id());   // none when the stock was right
            show(c, p == null ? BigDecimal.ZERO : p.qty(), StockDocuments.amount(p == null ? BigDecimal.ZERO : p.value(), currency));
        }
        count.set("inventory_account", inventory);
        count.set("shortage_account", accounts.countShortage());
        count.set("surplus_account", accounts.countSurplus());
        documents.post(count, date, voucher, Message.of("stock.ledger.count", "warehouse", warehouse));
    }

    @Override
    public void onCancel(Document count) {
        List<String> opposite = new ArrayList<>();
        if (count.rows("items").stream().anyMatch(r -> sign(r) < 0)) opposite.add("shortage_account");
        if (count.rows("items").stream().anyMatch(r -> sign(r) > 0)) opposite.add("surplus_account");
        documents.cancel(count, Map.of(count.getString("warehouse"), count.getString("inventory_account")), opposite);
    }

    private static int sign(Document.Row row) { return row.get("difference") == null ? 0 : StockDocuments.number(row.get("difference")).signum(); }

    /** Expected is taken back from the difference, so it and the count always differ by exactly what was posted. */
    private static void show(Counted item, BigDecimal difference, BigDecimal value) {
        for (Line l : item.others()) List.of("expected_qty", "difference", "value").forEach(l.row().data()::remove);
        item.first().row().set("expected_qty", StockDocuments.shown(item.total().subtract(difference)));
        item.first().row().set("difference", StockDocuments.shown(difference));
        item.first().row().set("value", value);
    }

    private List<Counted> check(Document count) {
        List<Message> errors = new ArrayList<>();
        if (StockDocuments.blank(count.get("warehouse"))) errors.add(Message.of("doctype.field.required", "field", "warehouse"));
        Map<String, Counted> items = new LinkedHashMap<>();
        Set<List<String>> seen = new HashSet<>();
        for (Line l : documents.lines(count, "counted_qty", true, errors)) {
            String unit = l.row().getString("unit");
            // Twice in one unit is more likely a row entered again than a second shelf.
            if (!seen.add(List.of(l.item(), unit))) errors.add(Message.of("stock.count.item-repeated", "field", l.at() + "item", "item", l.item(), "unit", unit));
            items.compute(l.item(), (item, sum) -> sum == null ? new Counted(l, List.of(), l.stockQty()) : sum.plus(l));
        }
        if (!errors.isEmpty()) throw DocValidationException.of(errors);
        return List.copyOf(items.values());
    }
}

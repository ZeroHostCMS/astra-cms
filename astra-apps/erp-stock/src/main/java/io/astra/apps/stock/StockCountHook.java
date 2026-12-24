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
import java.util.ArrayList;
import java.util.Currency;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** A stock count. What a draft shows as expected is for the people counting; what is posted the stock ledger works out itself. */
@ApplicationScoped
public class StockCountHook implements DocLifecycleHook {

    static final String DOCTYPE = "StockCount";

    @Inject StockDocuments documents;
    @Inject StockLedger stock;

    @Override
    public String doctype() { return DOCTYPE; }

    @Override
    public void beforeSave(Document count) {
        List<Line> lines = check(count);
        Map<String, BigDecimal> inStock = new HashMap<>();
        for (Balance b : stock.balances(count.getString("warehouse"))) inStock.put(b.item(), b.qty());
        for (Line l : lines) show(l, l.stockQty().subtract(inStock.getOrDefault(l.item(), BigDecimal.ZERO)));
    }

    @Override
    public void onSubmit(Document count) {
        List<Line> lines = check(count);
        InventoryAccounts accounts = documents.accounts();
        Currency currency = documents.currency();
        String warehouse = count.getString("warehouse");
        String inventory = accounts.of(warehouse);
        Map<String, Posted> posted = new HashMap<>();
        Voucher voucher = new Voucher();
        for (Posted p : stock.post(DOCTYPE, count.name(), StockDocuments.date(count),
                lines.stream().map(l -> Movement.counted(l.row().id(), l.item(), warehouse, l.stockQty(), l.unit())).toList())) {
            posted.put(p.row(), p);
            voucher.move(inventory, p.qty().signum() > 0 ? accounts.countSurplus() : accounts.countShortage(), p.value());
        }
        for (Line l : lines) {
            Posted p = posted.get(l.row().id());   // none when the stock was right
            show(l, p == null ? BigDecimal.ZERO : p.qty());
            l.row().set("value", StockDocuments.amount(p == null ? BigDecimal.ZERO : p.value(), currency));
        }
        count.set("inventory_account", inventory);
        documents.post(count, StockDocuments.date(count), voucher, Message.of("stock.ledger.count", "warehouse", warehouse));
    }

    @Override
    public void onCancel(Document count) {
        documents.cancel(count, Map.of(count.getString("warehouse"), count.getString("inventory_account")));
    }

    /** Taken back from the difference, so expected and counted always differ by exactly what was posted. */
    private static void show(Line line, BigDecimal difference) {
        line.row().set("expected_qty", StockDocuments.shown(line.stockQty().subtract(difference)));
        line.row().set("difference", StockDocuments.shown(difference));
    }

    private List<Line> check(Document count) {
        List<Message> errors = new ArrayList<>();
        documents.checkDate(count, errors);
        if (StockDocuments.blank(count.get("warehouse"))) errors.add(Message.of("doctype.field.required", "field", "warehouse"));
        List<Line> lines = documents.lines(count, "counted_qty", true, errors);
        Set<String> seen = new HashSet<>();
        for (Line l : lines) {
            // A second row would undo the first instead of adding to it.
            if (!seen.add(l.item())) errors.add(Message.of("stock.count.item-repeated", "field", l.at() + "item", "item", l.item()));
        }
        if (!errors.isEmpty()) throw DocValidationException.of(errors);
        return lines;
    }
}

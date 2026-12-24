package io.astra.apps.erp;

import io.astra.spi.doc.DocValidationException;
import io.astra.spi.doc.Document;
import io.astra.spi.hook.DocLifecycleHook;
import io.astra.spi.i18n.Message;
import jakarta.enterprise.context.ApplicationScoped;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** An item on sale has a price and a tax category; each purchase unit is listed once, with how many stock units it holds. */
@ApplicationScoped
public class ItemHook implements DocLifecycleHook {

    @Override
    public String doctype() { return "Item"; }

    @Override
    public void beforeSave(Document item) {
        List<Message> errors = new ArrayList<>();
        Masters.requireSameCode(item, errors);
        if (!Masters.blank(item.get("sale_price")) && item.money("sale_price").signum() < 0) {
            errors.add(Message.of("erp.item.price-negative", "field", "sale_price"));
        }
        if (sellable(item)) {
            for (String field : List.of("sale_price", "tax_category")) {
                if (Masters.blank(item.get(field))) errors.add(Message.of("erp.item.sellable-incomplete", "field", field));
            }
        }
        checkPurchaseUnits(item, errors);
        if (!errors.isEmpty()) throw DocValidationException.of(errors);
    }

    /** Anything but an explicit no counts as yes, so a value that only looks true cannot skip the price. */
    private static boolean sellable(Document item) {
        return !Masters.blank(item.get("sellable")) && !"false".equals(item.getString("sellable"));
    }

    private static void checkPurchaseUnits(Document item, List<Message> errors) {
        Set<String> seen = new HashSet<>();
        int i = 0;
        for (Document.Row row : item.rows("purchase_units")) {
            String at = "purchase_units[" + i++ + "].";
            String unit = row.getString("unit");
            if (unit != null && unit.equals(item.getString("stock_unit"))) {
                errors.add(Message.of("erp.item.unit-is-stock-unit", "field", at + "unit", "unit", unit));
            } else if (unit != null && !seen.add(unit)) {
                errors.add(Message.of("erp.item.unit-repeated", "field", at + "unit", "unit", unit));
            }
            BigDecimal factor = Masters.number(row.get("factor"));
            if (factor == null || factor.signum() <= 0) {
                errors.add(Message.of("erp.item.factor-invalid", "field", at + "factor", "value", row.get("factor")));
            }
        }
    }
}

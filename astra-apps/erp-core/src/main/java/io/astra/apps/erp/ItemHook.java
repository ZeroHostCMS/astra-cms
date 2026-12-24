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

/** An item on sale has a price and a tax category; each other unit is listed once, with how many stock units it holds. */
@ApplicationScoped
public class ItemHook implements DocLifecycleHook {

    // Quantities are kept with six decimals, so a smaller factor would turn a quantity into nothing.
    private static final BigDecimal MAX_FACTOR = BigDecimal.valueOf(1_000_000);
    private static final int FACTOR_DECIMALS = 6;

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
        if (Masters.blank(item.get("stock_unit"))) errors.add(Message.of("erp.item.stock-unit-missing", "field", "stock_unit"));   // an overlay may have made it optional
        checkUnits(item, errors);
        if (!errors.isEmpty()) throw DocValidationException.of(errors);
    }

    /** Anything but an explicit no counts as yes, so a value that only looks true cannot skip the price. */
    private static boolean sellable(Document item) {
        return !Masters.blank(item.get("sellable")) && !"false".equals(item.getString("sellable"));
    }

    private static void checkUnits(Document item, List<Message> errors) {
        Set<String> seen = new HashSet<>();
        int i = 0;
        for (Document.Row row : item.rows("units")) {
            String at = "units[" + i++ + "].";
            String unit = row.getString("unit");
            if (unit != null && unit.equals(item.getString("stock_unit"))) {
                errors.add(Message.of("erp.item.unit-is-stock-unit", "field", at + "unit", "unit", unit));
            } else if (unit != null && !seen.add(unit)) {
                errors.add(Message.of("erp.item.unit-repeated", "field", at + "unit", "unit", unit));
            }
            BigDecimal factor = Masters.number(row.get("factor"));
            if (factor == null || factor.signum() <= 0 || factor.compareTo(MAX_FACTOR) > 0 || factor.stripTrailingZeros().scale() > FACTOR_DECIMALS) {
                errors.add(Message.of("erp.item.factor-invalid", "field", at + "factor", "value", row.get("factor"), "max", MAX_FACTOR.toPlainString(), "digits", FACTOR_DECIMALS));
            }
        }
    }
}

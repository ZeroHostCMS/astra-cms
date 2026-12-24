package io.astra.apps.stock;

import io.astra.spi.doc.DocValidationException;
import io.astra.spi.doc.Document;
import io.astra.spi.doc.DocumentService;
import io.astra.spi.doc.DocumentService.LockMode;
import io.astra.spi.hook.DocLifecycleHook;
import io.astra.spi.i18n.Message;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * A recipe makes an item that is sold and not stocked out of items that are. An item has at most one active recipe for
 * each size: whoever changes which one that is holds the item, and the old one gives way in the same transaction.
 */
@ApplicationScoped
public class RecipeHook implements DocLifecycleHook {

    private static final BigDecimal HUNDRED = BigDecimal.valueOf(100);

    @Inject DocumentService docs;

    @Override
    public String doctype() { return Recipes.DOCTYPE; }

    @Override
    public void beforeSave(Document recipe) {
        recipe.set("size", Recipes.size(recipe.getString("size")));
        check(recipe);
    }

    @Override
    public void onSubmit(Document recipe) {
        String item = recipe.getString("item");
        docs.lock("Item", item, LockMode.EXCLUSIVE);
        check(recipe);   // the items may have changed since the draft was saved
        String size = Recipes.sizeKey(recipe.getString("size"));
        for (Document old : Recipes.active(docs, item)) {
            if (!size.equals(Recipes.sizeKey(old.getString("size")))) continue;
            if (docs.updateSystemFields(Recipes.DOCTYPE, old.name(), old.version(), Map.of("active", false)).isEmpty()) {
                throw DocValidationException.of("doc.concurrent-modification", "doctype", Recipes.DOCTYPE, "name", old.name());
            }
        }
        recipe.set("active", true);
    }

    @Override
    public void onCancel(Document recipe) {
        docs.lock("Item", recipe.getString("item"), LockMode.EXCLUSIVE);
        recipe.set("active", false);
    }

    private void check(Document recipe) {
        List<Message> errors = new ArrayList<>();
        docs.get("Item", recipe.getString("item")).ifPresent(item -> {   // the kernel reports a Link that leads nowhere
            if (!"true".equals(item.getString("sellable"))) errors.add(Message.of("recipe.item-not-on-sale", "field", "item", "item", item.name()));
            if (Recipes.stocked(item)) errors.add(Message.of("recipe.item-stocked", "field", "item", "item", item.name()));
        });
        requirePositive("yield", recipe.get("yield"), errors);
        Map<String, Optional<Document>> units = new HashMap<>();
        Set<String> seen = new HashSet<>();
        int i = 0;
        for (Document.Row row : recipe.rows("ingredients")) checkIngredient(row, "ingredients[" + i++ + "].", seen, units, errors);
        if (!errors.isEmpty()) throw DocValidationException.of(errors);
    }

    private void checkIngredient(Document.Row row, String at, Set<String> seen, Map<String, Optional<Document>> units, List<Message> errors) {
        String code = row.getString("item");
        String unit = row.getString("unit");
        if (!seen.add(code)) {
            errors.add(Message.of("recipe.ingredient-repeated", "field", at + "item", "item", code));
        } else {
            docs.get("Item", code).ifPresent(item -> {
                if (!Recipes.stocked(item)) errors.add(Message.of("recipe.ingredient-not-stocked", "field", at + "item", "item", code));
                if ("false".equals(item.getString("active"))) errors.add(Message.of("recipe.ingredient-inactive", "field", at + "item", "item", code));
                if (Units.factor(item, unit).isEmpty()) errors.add(Message.of("recipe.unit-not-listed", "field", at + "unit", "item", code, "unit", unit));
            });
        }
        if (requirePositive(at + "quantity", row.get("quantity"), errors)) {
            boolean fractions = units.computeIfAbsent(unit, u -> docs.get("UoM", u)).map(u -> "true".equals(u.getString("allow_fractions"))).orElse(true);
            if (!fractions && Recipes.number(row.get("quantity")).stripTrailingZeros().scale() > 0) {
                errors.add(Message.of("recipe.quantity-not-whole", "field", at + "quantity", "value", row.get("quantity"), "unit", unit));
            }
        }
        BigDecimal waste = Recipes.number(row.get("waste_percent"));
        if (waste != null && (waste.signum() < 0 || waste.compareTo(HUNDRED) >= 0)) {
            errors.add(Message.of("recipe.waste-out-of-range", "field", at + "waste_percent", "value", row.get("waste_percent")));
        }
    }

    private static boolean requirePositive(String field, Object value, List<Message> errors) {
        BigDecimal number = Recipes.number(value);
        if (number != null && number.signum() > 0) return true;
        errors.add(Message.of("recipe.quantity-invalid", "field", field, "value", value));
        return false;
    }
}

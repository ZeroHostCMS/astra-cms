package io.astra.apps.pos;

import io.astra.spi.doc.DocValidationException;
import io.astra.spi.doc.Document;
import io.astra.spi.doc.DocumentService;
import io.astra.spi.doc.DocumentService.Selection;
import io.astra.spi.hook.DocLifecycleHook;
import io.astra.spi.i18n.Message;
import io.astra.spi.security.Caller;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * An option is known everywhere as {@code <group>:<option>}, so it is unambiguous however many groups an item has. Both
 * codes stay once they are saved: a till without a connection may still sell an option that was meanwhile taken off the
 * menu, and its ingredients have to be found then.
 */
@ApplicationScoped
public class ModifierGroupHook implements DocLifecycleHook {

    /** Without {@link MenuPriceBook#SEPARATOR}, spaces and commas, so that several options can be written one after the other. */
    private static final Pattern CODE = Pattern.compile("[A-Za-z0-9_-]{1,30}");

    private static final int MAX_GROUPS = 1000;
    private static final int MAX_ITEMS = 5000;

    @Inject DocumentService docs;
    @Inject Caller caller;

    @Override
    public String doctype() { return "ModifierGroup"; }

    @Override
    public void beforeSave(Document group) {
        Pos.requirePerson(caller, "pos.modifier.agent-changes");   // which items, how many choices, which options: all of it changes what customers pay
        List<Message> errors = new ArrayList<>();
        String code = group.getString("code");
        if (group.name() != null && !group.name().equals(code)) {
            errors.add(Message.of("pos.modifier.code-fixed", "field", "code", "current", group.name()));
        } else {
            checkCode("code", code, errors);
        }
        MenuTargets.check(group, "applies_to", errors);
        Set<String> options = checkOptions(group, errors);
        checkChoices(group, errors);
        checkEffects(group, options, errors);
        checkSizes(group, errors);
        if (!errors.isEmpty()) throw DocValidationException.of(errors);
    }

    private static void checkCode(String field, String code, List<Message> errors) {
        if (code != null && !CODE.matcher(code).matches()) errors.add(Message.of("pos.modifier.code-invalid", "field", field, "value", code));
    }

    private Set<String> checkOptions(Document group, List<Message> errors) {
        Set<String> codes = new HashSet<>();
        Set<String> seen = new HashSet<>();
        int i = 0;
        for (Document.Row row : group.rows("options")) {
            String at = "options[" + i++ + "].code";
            String code = row.getString("code");
            if (code == null) continue;   // the kernel reports it
            checkCode(at, code, errors);
            codes.add(code);
            if (!seen.add(code.toUpperCase(Locale.ROOT))) errors.add(Message.of("pos.modifier.option-repeated", "field", at, "option", code));
        }
        if (group.name() != null) {
            docs.get(doctype(), group.name()).ifPresent(before -> before.rows("options").stream().map(row -> row.getString("code")).filter(code -> !codes.contains(code))
                    .forEach(code -> errors.add(Message.of("pos.modifier.option-removed", "field", "options", "option", code))));
        }
        return codes;
    }

    private static void checkChoices(Document group, List<Message> errors) {
        long min = min(group);
        long max = max(group);
        if (min < 0 || max < 1 || min > max) {
            errors.add(Message.of("pos.modifier.choices-invalid", "field", "min_choices"));
            return;
        }
        long offered = group.rows("options").stream().filter(MenuTargets::active).count();
        if (!"false".equals(group.getString("active")) && offered < min) {
            errors.add(Message.of("pos.modifier.options-too-few", "field", "options", "min", min));
        }
        if (max > 1 && group.rows("options").stream().anyMatch(row -> !MenuTargets.blank(row.get("size")))) {
            errors.add(Message.of("pos.modifier.one-size", "field", "max_choices"));
        }
    }

    static long min(Document group) { return MenuTargets.blank(group.get("min_choices")) ? 0 : MenuTargets.number(group.get("min_choices")).longValueExact(); }

    static long max(Document group) { return MenuTargets.blank(group.get("max_choices")) ? 1 : MenuTargets.number(group.get("max_choices")).longValueExact(); }

    /**
     * An item takes its size from one group. Two groups saved at the same moment, or an item moved to another item group
     * later, can still give it two; a cart with a size from each is refused then.
     */
    private void checkSizes(Document group, List<Message> errors) {
        if ("false".equals(group.getString("active")) || !sized(group)) return;
        List<Document> others = docs.findTogether(List.of(new Selection(doctype(), Map.of("active", "true"), List.of("applies_to", "options"), MAX_GROUPS))).getFirst();
        Set<String> covered = covered(group);
        for (Document other : others) {
            if (other.name().equals(group.name()) || !sized(other) || Collections.disjoint(covered, covered(other))) continue;
            errors.add(Message.of("pos.modifier.size-twice", "field", "options", "group", other.name()));
            return;
        }
    }

    private static boolean sized(Document group) {
        return group.rows("options").stream().anyMatch(row -> MenuTargets.active(row) && !MenuTargets.blank(row.get("size")));
    }

    /** The items that a group is for, those of its item groups included. */
    private Set<String> covered(Document group) {
        Set<String> items = new HashSet<>(MenuTargets.named(group, "applies_to", "item"));
        List<Selection> groups = MenuTargets.named(group, "applies_to", "group").stream()
                .map(code -> new Selection("Item", Map.of("group", code), List.of(), MAX_ITEMS)).toList();
        docs.findTogether(groups).forEach(found -> found.forEach(item -> items.add(item.name())));
        // An item group without items yet: two modifier groups for it will clash as soon as it has one.
        MenuTargets.named(group, "applies_to", "group").forEach(code -> items.add("group " + code));
        return items;
    }

    private void checkEffects(Document group, Set<String> options, List<Message> errors) {
        Set<String> seen = new HashSet<>();
        Map<String, Document> items = new HashMap<>();
        int i = 0;
        for (Document.Row row : group.rows("effects")) {
            String at = "effects[" + i++ + "].";
            String option = row.getString("option");
            String item = row.getString("item");
            if (option != null && !options.contains(option)) {
                errors.add(Message.of("pos.modifier.effect-option-unknown", "field", at + "option", "option", option));
            } else if (!seen.add(option + " " + item)) {
                errors.add(Message.of("pos.modifier.effect-repeated", "field", at + "item", "option", option, "item", item));
            }
            BigDecimal quantity = MenuTargets.number(row.get("quantity"));
            BigDecimal share = MenuTargets.number(row.get("share"));
            String unit = MenuTargets.blank(row.get("unit")) ? null : row.getString("unit");
            if ((quantity == null) == (share == null) || (quantity == null) != (unit == null)) {
                errors.add(Message.of("pos.modifier.effect-incomplete", "field", at + "quantity"));
            } else if (share != null) {
                if (share.signum() < 0) errors.add(Message.of("pos.modifier.share-negative", "field", at + "share", "value", row.get("share")));
            } else {
                if (quantity.signum() == 0) errors.add(Message.of("pos.modifier.quantity-zero", "field", at + "quantity"));
                Document ingredient = item == null ? null : items.computeIfAbsent(item, code -> docs.get("Item", code).orElse(null));
                if (ingredient != null && !lists(ingredient, unit)) {
                    errors.add(Message.of("pos.modifier.unit-not-listed", "field", at + "unit", "item", item, "unit", unit));
                }
            }
        }
    }

    private static boolean lists(Document item, String unit) {
        return unit.equals(item.getString("stock_unit")) || item.rows("units").stream().anyMatch(row -> unit.equals(row.getString("unit")));
    }
}

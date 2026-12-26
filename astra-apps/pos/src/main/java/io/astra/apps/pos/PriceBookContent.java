package io.astra.apps.pos;

import io.astra.spi.doc.DocValidationException;
import io.astra.spi.doc.Document;
import io.astra.spi.doc.DocumentService;
import io.astra.spi.doc.DocumentService.Selection;
import io.astra.spi.tenant.TenantProfile;
import io.astra.spi.time.BusinessClock;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.math.BigDecimal;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Puts the current menu into the form that {@link MenuPriceBook} and tills read. Amounts are whole numbers of the
 * currency's smallest unit; what has no value is left out. Everybody who sells reads a book, so it holds no ingredient,
 * recipe, cost or bank account.
 */
@ApplicationScoped
public class PriceBookContent {

    /** More of one kind than any shop has. A book without some of them would be wrong, so then there is none. */
    private static final int MAX = 5000;

    @Inject DocumentService docs;
    @Inject TenantProfile profile;
    @Inject BusinessClock clock;

    /** The version that a till gets when it asks now, whether or not that book was stored yet. */
    String version() { return PosPriceBookHook.digest(compose()); }

    /** Everything is read as it was at one moment: a new price never comes without the promotion that was saved with it. */
    Map<String, Object> compose() {
        List<Selection> selections = List.of(
                new Selection("Company", Map.of(), List.of("tax_method"), 1),   // a tenant has one
                all("ItemGroup", Map.of("active", "true"), "title", "sort_order"),
                all("Item", Map.of("sellable", "true", "active", "true"), "title", "group", "sale_price", "tax_category"),   // not its image
                all("TaxCategory", Map.of(), "receipt_label", "rate_percent", "later_rates"),
                all("ModifierGroup", Map.of("active", "true"), "title", "min_choices", "max_choices", "sort_order", "applies_to", "options"),
                all(PosPromotionHook.DOCTYPE, Map.of("docstatus", "1"), "title", "kind", "percent", "amount_off", "buy_qty", "get_qty", "combo_price", "combo",
                        "applies_to", "priority", "stores", "start_date", "end_date", "start_time", "end_time",
                        "monday", "tuesday", "wednesday", "thursday", "friday", "saturday", "sunday"));
        List<List<Document>> found = docs.findTogether(selections);
        if (found.get(0).isEmpty()) throw DocValidationException.of("pos.price-book.no-company");
        for (int i = 1; i < found.size(); i++) {
            if (found.get(i).size() > MAX) throw DocValidationException.of("pos.price-book.too-large", "doctype", selections.get(i).doctype(), "max", MAX);
        }
        List<Document> groups = sorted(found.get(1));
        Set<String> shown = new HashSet<>();
        groups.forEach(g -> shown.add(g.name()));
        List<Document> items = sorted(found.get(2)).stream().filter(i -> shown.contains(i.getString("group"))).toList();
        Set<String> taxes = new HashSet<>();
        items.forEach(i -> taxes.add(i.getString("tax_category")));
        Map<String, Object> book = new LinkedHashMap<>();
        book.put("rules", MenuPriceBook.RULES);
        book.put("currency", profile.baseCurrency().getCurrencyCode());
        book.put("tax_method", found.get(0).getFirst().getString("tax_method"));
        book.put("taxes", sorted(found.get(3)).stream().filter(t -> taxes.contains(t.name())).map(PriceBookContent::tax).toList());
        book.put("groups", groups.stream().map(g -> named(g.name(), g.getString("title"))).toList());
        book.put("items", items.stream().map(PriceBookContent::item).toList());
        book.put("modifiers", sorted(found.get(4)).stream().map(PriceBookContent::modifier).filter(m -> m.containsKey("options")).toList());
        // An offer of last night may still run after midnight, when its last day is over.
        LocalDate yesterday = clock.today().minusDays(1);
        book.put("promotions", found.get(5).stream()
                .filter(p -> MenuTargets.blank(p.get("end_date")) || !LocalDate.parse(p.getString("end_date")).isBefore(yesterday))
                .sorted(Comparator.comparingLong(PosPromotionHook::priority).reversed().thenComparing(d -> d.name()))
                .map(PriceBookContent::promotion).toList());
        return book;
    }

    /** One more than allowed, which tells that there are too many. */
    private static Selection all(String doctype, Map<String, String> filters, String... fields) {
        return new Selection(doctype, filters, List.of(fields), MAX + 1);
    }

    /** In the order of the menu, and by code where that says nothing. */
    private static List<Document> sorted(List<Document> documents) {
        return documents.stream().sorted(Comparator.comparingLong(PriceBookContent::position).thenComparing(d -> d.name())).toList();
    }

    private static long position(Document doc) { return MenuTargets.blank(doc.get("sort_order")) ? 0 : MenuTargets.number(doc.get("sort_order")).longValueExact(); }

    private static Map<String, Object> named(String code, String title) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("code", code);
        out.put("title", title);
        return out;
    }

    private static Map<String, Object> tax(Document category) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("code", category.name());
        out.put("label", category.getString("receipt_label"));
        if (!MenuTargets.blank(category.get("rate_percent"))) out.put("rate", plain(category.get("rate_percent")));
        // All of them, whatever day it is: a till that is offline changes over by itself, and a book does not change at midnight.
        put(out, "later", category.rows("later_rates").stream().map(row -> {
            Map<String, Object> rate = new LinkedHashMap<>();
            rate.put("from", row.getString("first_day"));
            rate.put("rate", plain(row.get("rate_percent")));
            return rate;
        }).toList());
        return out;
    }

    private static Map<String, Object> item(Document item) {
        Map<String, Object> out = named(item.name(), item.getString("title"));
        out.put("group", item.getString("group"));
        out.put("price", item.money("sale_price").minorUnits());
        out.put("tax", item.getString("tax_category"));
        return out;
    }

    private static Map<String, Object> modifier(Document group) {
        Map<String, Object> out = named(group.name(), group.getString("title"));
        out.put("min", ModifierGroupHook.min(group));
        out.put("max", ModifierGroupHook.max(group));
        put(out, "items", MenuTargets.named(group, "applies_to", "item"));
        put(out, "groups", MenuTargets.named(group, "applies_to", "group"));
        List<Map<String, Object>> options = new ArrayList<>();
        for (Document.Row row : group.rows("options")) {
            if (!MenuTargets.active(row)) continue;
            Map<String, Object> option = named(group.name() + MenuPriceBook.SEPARATOR + row.getString("code"), row.getString("title"));
            option.put("price", MenuTargets.blank(row.get("price_change")) ? 0 : row.money("price_change").minorUnits());
            if (!MenuTargets.blank(row.get("size"))) option.put("sized", true);   // that it has one, and not which recipe it means
            options.add(option);
        }
        put(out, "options", options);
        return out;
    }

    static Map<String, Object> promotion(Document p) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("name", p.name());
        out.put("title", p.getString("title"));
        out.put("priority", PosPromotionHook.priority(p));
        out.put("kind", p.getString("kind"));
        if (!MenuTargets.blank(p.get("percent"))) out.put("percent", plain(p.get("percent")));
        for (String amount : List.of("amount_off", "combo_price")) if (!MenuTargets.blank(p.get(amount))) out.put("amount", p.money(amount).minorUnits());
        if (!MenuTargets.blank(p.get("buy_qty"))) out.put("buy", MenuTargets.number(p.get("buy_qty")).longValueExact());
        if (!MenuTargets.blank(p.get("get_qty"))) out.put("get", MenuTargets.number(p.get("get_qty")).longValueExact());
        put(out, "combo", combo(p));
        put(out, "items", MenuTargets.named(p, "applies_to", "item"));
        put(out, "groups", MenuTargets.named(p, "applies_to", "group"));
        put(out, "stores", MenuTargets.named(p, "stores", "store"));
        out.put("first", p.getString("start_date"));
        if (!MenuTargets.blank(p.get("end_date"))) out.put("last", p.getString("end_date"));
        if (!MenuTargets.blank(p.get("start_time"))) {
            out.put("from", p.getString("start_time"));
            out.put("until", p.getString("end_time"));
        }
        List<Integer> days = new ArrayList<>();
        for (DayOfWeek day : DayOfWeek.values()) if ("true".equals(p.getString(day.name().toLowerCase(Locale.ROOT)))) days.add(day.getValue());
        put(out, "days", days);
        return out;
    }

    /** Named items come before groups: a group would otherwise take the very piece that a named item needs. */
    private static List<Map<String, Object>> combo(Document p) {
        List<Map<String, Object>> parts = new ArrayList<>();
        for (String field : List.of("item", "group")) {
            for (Document.Row row : p.rows("combo")) {
                if (MenuTargets.blank(row.get(field))) continue;
                Map<String, Object> part = new LinkedHashMap<>();
                part.put(field, row.getString(field));
                part.put("qty", PosPromotionHook.pieces(row));
                parts.add(part);
            }
        }
        return parts;
    }

    private static void put(Map<String, Object> out, String field, List<?> values) {
        if (!values.isEmpty()) out.put(field, values);
    }

    /** A percentage as text, written in one way only: a number in JSON may lose digits, and 8 and 8.0 are one rate. */
    private static String plain(Object number) { return new BigDecimal(number.toString()).stripTrailingZeros().toPlainString(); }
}

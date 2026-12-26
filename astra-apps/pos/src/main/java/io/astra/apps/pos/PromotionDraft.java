package io.astra.apps.pos;

import io.astra.spi.doc.DocValidationException;
import io.astra.spi.doc.Document;
import io.astra.spi.doc.DocumentService;
import io.astra.spi.i18n.InvalidArgumentException;
import io.astra.spi.i18n.Message;
import io.astra.spi.money.Money;
import io.astra.spi.tenant.TenantProfile;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.math.BigDecimal;
import java.time.DayOfWeek;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Currency;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * An offer that a model describes in the arguments of a tool and that is no document yet. The kernel checks a document
 * when it is saved; this one is not, so it is checked here by the same rules before anything is calculated with it.
 */
@ApplicationScoped
class PromotionDraft {

    private static final Set<String> TEXTS = Set.of("title", "kind", "start_date", "end_date", "start_time", "end_time");
    private static final Set<String> WHOLE_NUMBERS = Set.of("buy_qty", "get_qty", "priority", "qty");
    private static final Set<String> AMOUNTS = Set.of("amount_off", "combo_price");
    private static final Set<String> WEEKDAYS = Set.copyOf(Arrays.stream(DayOfWeek.values()).map(d -> d.name().toLowerCase(Locale.ROOT)).toList());
    private static final Map<String, Set<String>> TABLES = Map.of("applies_to", Set.of("item", "group"), "combo", Set.of("item", "group", "qty"), "stores", Set.of("store"));
    private static final Map<String, String> LINKS = Map.of("item", "Item", "group", "ItemGroup", "store", "Store");

    private static final int MOST_TEXT = 200;
    private static final int MOST_ROWS = 200;
    /** As many digits before the point as the kernel allows an amount, and more decimals than any percentage has. */
    private static final int MOST_DIGITS = 14;
    private static final int MOST_DECIMALS = 6;

    @Inject DocumentService docs;
    @Inject TenantProfile tenant;

    /** The arguments that describe an offer, for the input schema of a tool. */
    static Map<String, Object> schema() {
        Map<String, Object> target = Map.of("item", type("string", "item code"), "group", type("string", "or item group code"));
        Map<String, Object> part = new LinkedHashMap<>(target);
        part.put("qty", type("integer", "pieces, 1 when left out"));
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("title", type("string", "name that staff and receipts show"));
        fields.put("kind", Map.of("type", "string", "enum", Arrays.stream(Promotion.Kind.values()).map(Enum::name).toList(),
                "description", "PercentOff needs percent; AmountOff needs amount_off; BuyGet needs buy_qty and get_qty (the cheapest pieces are free); Combo needs combo_price and combo"));
        fields.put("percent", type("number", "PercentOff: above 0, up to 100"));
        fields.put("amount_off", type("number", "AmountOff: off each piece, in the shop's currency"));
        fields.put("buy_qty", type("integer", "BuyGet: pieces to pay for"));
        fields.put("get_qty", type("integer", "BuyGet: pieces free with them"));
        fields.put("combo_price", type("number", "Combo: price of one set without options"));
        fields.put("combo", rows("Combo: what one set consists of", part));
        fields.put("applies_to", rows("items and groups it is for; left out: everything. Not for Combo", target));
        fields.put("stores", rows("stores it is for; left out: all", Map.of("store", type("string", "store code"))));
        fields.put("priority", type("integer", "0 to 1000, the highest is applied first; 0 when left out"));
        fields.put("start_date", type("string", "first day, YYYY-MM-DD"));
        fields.put("end_date", type("string", "last day, YYYY-MM-DD; left out: until somebody stops it"));
        fields.put("start_time", type("string", "from HH:MM; left out: all day"));
        fields.put("end_time", type("string", "until HH:MM, that minute not included"));
        for (DayOfWeek day : DayOfWeek.values()) fields.put(day.name().toLowerCase(Locale.ROOT), type("boolean", "runs on this day; no day set: every day"));
        return Map.of("type", "object", "properties", fields, "required", List.of("kind"));
    }

    private static Map<String, Object> type(String type, String description) { return Map.of("type", type, "description", description); }

    private static Map<String, Object> rows(String description, Map<String, Object> fields) {
        return Map.of("type", "array", "description", description, "items", Map.of("type", "object", "properties", fields));
    }

    /**
     * The offer as a document that was never saved.
     *
     * @throws DocValidationException when it is not one that could be saved, its title and first day aside
     */
    Document of(Object given) {
        if (!(given instanceof Map<?, ?> fields)) throw new InvalidArgumentException(Message.of("doctype.field.required", "field", "draft"));
        Currency currency = tenant.baseCurrency();
        List<Message> errors = new ArrayList<>();
        Map<String, Object> data = new LinkedHashMap<>();
        fields.forEach((k, value) -> {
            String field = String.valueOf(k);
            if (value == null) return;
            if (TABLES.containsKey(field)) data.put(field, table(field, value, errors));
            else data.put(field, value(field, field, value, currency, errors));
        });
        if (!errors.isEmpty()) throw DocValidationException.of(errors);
        Document draft = new Document(PosPromotionHook.DOCTYPE, data).currencies(field -> currency);
        PosPromotionHook.check(draft);
        requireTargets(draft);
        return draft;
    }

    private static List<Map<String, Object>> table(String table, Object value, List<Message> errors) {
        List<Map<String, Object>> rows = new ArrayList<>();
        if (!(value instanceof List<?> list) || list.size() > MOST_ROWS) {
            errors.add(invalid(table));
            return rows;
        }
        for (Object row : list) {
            String at = table + "[" + rows.size() + "]";
            Map<String, Object> cells = new LinkedHashMap<>();
            rows.add(cells);
            if (!(row instanceof Map<?, ?> given)) {
                errors.add(invalid(at));
                continue;
            }
            given.forEach((k, cell) -> {
                String field = String.valueOf(k);
                if (cell == null) return;
                if (!TABLES.get(table).contains(field)) errors.add(Message.of("doctype.field.unknown", "field", at + "." + field, "doctype", PosPromotionHook.DOCTYPE));
                else cells.put(field, value(field, at + "." + field, cell, null, errors));
            });
        }
        return rows;
    }

    /** The value in the type its field has, or null after noting what is wrong with it. */
    private static Object value(String field, String at, Object value, Currency currency, List<Message> errors) {
        if (WEEKDAYS.contains(field)) {
            if (value instanceof Boolean) return value;
        } else if (TEXTS.contains(field) || LINKS.containsKey(field)) {
            if (value instanceof String text && text.length() <= MOST_TEXT) return text;
        } else if (field.equals("percent") || AMOUNTS.contains(field) || WHOLE_NUMBERS.contains(field)) {
            BigDecimal number = number(value);
            if (number != null && WHOLE_NUMBERS.contains(field) && number.stripTrailingZeros().scale() <= 0 && number.abs().compareTo(BigDecimal.valueOf(Integer.MAX_VALUE)) <= 0) {
                return number.intValueExact();
            }
            if (number != null && (field.equals("percent") || AMOUNTS.contains(field) && Money.fits(number, currency))) return number;
        } else {
            errors.add(Message.of("doctype.field.unknown", "field", at, "doctype", PosPromotionHook.DOCTYPE));
            return null;
        }
        errors.add(invalid(at));
        return null;
    }

    /** Null for what is no number, or one so long that calculating with it would take all the memory there is. */
    private static BigDecimal number(Object value) {
        if (!(value instanceof Number) && !(value instanceof String)) return null;
        String text = value.toString().strip();
        if (text.length() > MOST_DIGITS + MOST_DECIMALS + 2) return null;
        try {
            BigDecimal number = new BigDecimal(text);
            return number.scale() > MOST_DECIMALS || (long) number.precision() - number.scale() > MOST_DIGITS ? null : number;
        } catch (NumberFormatException notANumber) {
            return null;
        }
    }

    private static Message invalid(String field) { return Message.of("pos.draft.value-invalid", "field", field); }

    /** An offer for an item that does not exist would show no effect, and look like one that is not worth making. */
    private void requireTargets(Document draft) {
        List<Message> errors = new ArrayList<>();
        LINKS.forEach((field, doctype) -> {
            Set<String> names = new TreeSet<>();
            for (String table : TABLES.keySet()) {
                draft.rows(table).stream().map(row -> row.getString(field)).filter(name -> !Pos.blank(name)).forEach(names::add);
            }
            Collection<String> found = docs.getAll(doctype, names).keySet();
            for (String name : names) if (!found.contains(name)) errors.add(Message.of("doc.link.not-found", "field", field, "doctype", doctype, "target", name));
        });
        if (!errors.isEmpty()) throw DocValidationException.of(errors);
    }
}

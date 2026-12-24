package io.astra.doctype.store;

import io.astra.spi.doc.DocValidationException;
import io.astra.spi.doc.Document;
import io.astra.spi.doctype.DocTypeDefinition;
import io.astra.spi.doctype.FieldDefinition;
import io.astra.spi.doctype.FieldType;
import io.astra.spi.i18n.Message;

import java.math.BigDecimal;
import java.time.DateTimeException;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Currency;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Rows of Table fields. A write replaces the whole list; a row that comes back with its {@code row_id} is the same row,
 * so it keeps the read-only cells that hooks computed, and a caller may send those back as it read them.
 */
final class ChildRows {

    static final int MAX_ROWS = 500;

    private ChildRows() { }

    /** What goes before a cell's name in an error. */
    static String at(FieldDefinition table, int row) { return table.name() + "[" + row + "]."; }

    /** The value of a Table field as rows; adds an error and returns none when it is something else. */
    @SuppressWarnings("unchecked")
    static List<Map<String, Object>> of(FieldDefinition table, Object value, List<Message> errors) {
        if (value == null) return List.of();
        if (!(value instanceof List<?> list) || !list.stream().allMatch(r -> r instanceof Map<?, ?>)) {
            errors.add(Message.of("doctype.table.not-rows", "field", table.name()));
            return List.of();
        }
        if (list.size() > MAX_ROWS) {
            errors.add(Message.of("doctype.table.too-many-rows", "field", table.name(), "rows", list.size(), "max", MAX_ROWS));
            return List.of();
        }
        return (List<Map<String, Object>>) list;
    }

    /**
     * Takes in the rows a caller wrote, in place of {@code input}'s: copies them, gives new ones an identifier, refuses
     * read-only cells that differ from the stored ones and writes date-times with their offset.
     *
     * @param stored the document before this write, null for a new one
     * @param base   the tenant's base currency: what a reader is shown for an empty CurrencyCode cell
     */
    static void accept(DocTypeDefinition def, Map<String, Object> input, Document stored,
                       Function<String, DocTypeDefinition> children, Supplier<ZoneId> zone, Supplier<Currency> base) {
        List<Message> errors = new ArrayList<>();
        for (FieldDefinition table : def.tables()) {
            if (input.get(table.name()) == null) continue;
            Map<String, Map<String, Object>> before = new HashMap<>();
            if (stored != null) stored.rows(table.name()).forEach(r -> before.put(r.id(), r.data()));
            DocTypeDefinition child = children.apply(table.options().getFirst());
            List<Map<String, Object>> rows = new ArrayList<>();
            Set<String> seen = new HashSet<>();
            for (Map<String, Object> given : of(table, input.get(table.name()), errors)) {
                String at = at(table, rows.size());
                Map<String, Object> row = new LinkedHashMap<>(given);
                Object id = row.get(DocTypeDefinition.ROW_ID);
                Map<String, Object> old = id == null ? Map.of() : before.get(id.toString());
                if (old == null || id != null && !seen.add(id.toString())) {
                    errors.add(Message.of("doctype.table.row-unknown", "field", at + DocTypeDefinition.ROW_ID, "row_id", id));
                    old = Map.of();
                }
                if (id == null) row.put(DocTypeDefinition.ROW_ID, newId());
                Datetimes.normalise(child, row, zone, at, errors);
                for (FieldDefinition f : child.fields()) {
                    if (!f.readOnly()) continue;
                    Object shown = old.get(f.name());
                    if (shown == null && f.type() == FieldType.CURRENCY_CODE && row.get(f.name()) != null) shown = base.get().getCurrencyCode();
                    if (row.containsKey(f.name()) && !same(f, row.get(f.name()), shown)) {
                        errors.add(Message.of("doctype.field.read-only", "field", at + f.name()));
                    }
                    if (old.get(f.name()) != null) row.put(f.name(), old.get(f.name()));
                    else row.remove(f.name());
                }
                rows.add(row);
            }
            input.put(table.name(), rows);
        }
        if (!errors.isEmpty()) throw DocValidationException.of(errors);
    }

    /** Gives an identifier to rows without one of their own: those that hooks added, or copied from another row. */
    static void identify(DocTypeDefinition def, Map<String, Object> data) {
        for (FieldDefinition table : def.tables()) {
            if (!(data.get(table.name()) instanceof List<?> list)) continue;
            List<Object> rows = new ArrayList<>();
            Set<Object> seen = new HashSet<>();
            for (Object o : list) {
                if (o instanceof Map<?, ?> cells && (cells.get(DocTypeDefinition.ROW_ID) == null || !seen.add(cells.get(DocTypeDefinition.ROW_ID)))) {
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put(DocTypeDefinition.ROW_ID, newId());
                    cells.forEach((k, v) -> { if (!DocTypeDefinition.ROW_ID.equals(k)) row.put(String.valueOf(k), v); });
                    rows.add(row);
                } else {
                    rows.add(o);
                }
            }
            data.put(table.name(), rows);
        }
    }

    /** The rows of {@code data} copied without their read-only cells, which hooks compute again for a new revision. */
    static void forgetComputed(DocTypeDefinition def, Map<String, Object> data, Function<String, DocTypeDefinition> children) {
        for (FieldDefinition table : def.tables()) {
            if (!(data.get(table.name()) instanceof List<?> list)) continue;
            DocTypeDefinition child = children.apply(table.options().getFirst());
            List<Object> rows = new ArrayList<>();
            for (Object o : list) {
                Map<String, Object> row = new LinkedHashMap<>();
                ((Map<?, ?>) o).forEach((k, v) -> row.put(String.valueOf(k), v));
                child.fields().stream().filter(FieldDefinition::readOnly).forEach(f -> row.remove(f.name()));
                rows.add(row);
            }
            data.put(table.name(), rows);
        }
    }

    private static String newId() { return UUID.randomUUID().toString(); }

    /** Whether a caller sent back what it read: 5 and 5.0 are one number, and an instant is the same in every zone. */
    private static boolean same(FieldDefinition f, Object given, Object stored) {
        if (given == null || stored == null) return given == stored;
        if (given instanceof Number && stored instanceof Number) {
            return new BigDecimal(given.toString()).compareTo(new BigDecimal(stored.toString())) == 0;
        }
        if (f.type() == FieldType.DATETIME) {
            try {
                return Datetimes.parse(given.toString(), ZoneOffset.UTC).toInstant().equals(Datetimes.parse(stored.toString(), ZoneOffset.UTC).toInstant());
            } catch (DateTimeException notADate) {
                return given.equals(stored);
            }
        }
        return Objects.equals(given, stored);
    }
}

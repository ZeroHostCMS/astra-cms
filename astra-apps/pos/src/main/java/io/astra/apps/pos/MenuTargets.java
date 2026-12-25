package io.astra.apps.pos;

import io.astra.spi.doc.Document;
import io.astra.spi.i18n.Message;

import java.math.BigDecimal;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Rows that name an item or an item group, and the values around them that modifier groups and promotions check alike. */
final class MenuTargets {

    private MenuTargets() { }

    /** Each row names one item or one group, and nothing is named twice. */
    static void check(Document doc, String table, List<Message> errors) {
        Set<String> seen = new HashSet<>();
        int i = 0;
        for (Document.Row row : doc.rows(table)) {
            String at = table + "[" + i++ + "].";
            boolean item = !blank(row.get("item"));
            if (item == !blank(row.get("group"))) {
                errors.add(Message.of("pos.menu.item-or-group", "field", at + "item"));
                continue;
            }
            String field = item ? "item" : "group";
            if (!seen.add(field + " " + row.getString(field))) errors.add(Message.of("pos.menu.repeated", "field", at + field, "value", row.getString(field)));
        }
    }

    static List<String> named(Document doc, String table, String field) {
        return doc.rows(table).stream().map(row -> row.getString(field)).filter(name -> !blank(name)).sorted().toList();
    }

    static boolean blank(Object value) { return value == null || value.toString().isBlank() || value instanceof List<?> rows && rows.isEmpty(); }

    /** The value of an Int or Float field; null when it is empty. */
    static BigDecimal number(Object value) { return blank(value) ? null : new BigDecimal(value.toString()); }

    static boolean active(Document.Row row) { return !"false".equals(row.getString("active")); }
}

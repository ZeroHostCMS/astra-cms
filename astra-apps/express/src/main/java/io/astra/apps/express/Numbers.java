package io.astra.apps.express;

import io.astra.spi.doc.Document;
import io.astra.spi.money.Money;

/** JSON numbers arrive as Integer, Long, Double or String depending on the client. */
final class Numbers {

    private Numbers() { }

    /** An amount as a JSON number: whole for currencies without decimals, like every VND amount, else with them. */
    static Number json(Money m) {
        return m.currency().getDefaultFractionDigits() == 0 ? (Number) m.minorUnits() : m.amount();
    }

    /** A document's Currency field, zero when it is empty. */
    static Money money(Document doc, String field) {
        Money m = doc.money(field);
        return m == null ? Money.zero(doc.currencyOf(field)) : m;
    }

    static double toDouble(Object v) {
        if (v == null) return 0;
        if (v instanceof Number n) return n.doubleValue();
        try {
            return Double.parseDouble(v.toString().trim());
        } catch (NumberFormatException e) {
            return Double.NaN;
        }
    }
}

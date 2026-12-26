package io.astra.apps.erp;

import io.astra.spi.doc.Document;
import io.astra.spi.i18n.Message;

import java.math.BigDecimal;
import java.util.List;

/** Checks that several master DocTypes share. */
final class Masters {

    private Masters() { }

    /**
     * A master is named by its code when it is created, and other documents link to that name. A code edited later would
     * no longer be what the document is found by, and could be the name of another one.
     */
    static void requireSameCode(Document doc, List<Message> errors) {
        if (doc.name() != null && !doc.name().equals(doc.getString("code"))) {
            errors.add(Message.of("erp.code.fixed", "field", "code", "current", doc.name()));
        }
    }

    /** The value when it is a JSON number, else null: a number sent as text would be stored as text. */
    static BigDecimal number(Object v) {
        try {
            return v instanceof Number ? new BigDecimal(v.toString()) : null;
        } catch (NumberFormatException e) {   // NaN and the infinities, which only Java callers can pass
            return null;
        }
    }

    /** Whether a store or a warehouse is in use: anything but an explicit no. */
    static boolean active(Document doc) { return !"false".equals(doc.getString("active")); }

    static boolean blank(Object v) { return v == null || v.toString().isBlank(); }
}

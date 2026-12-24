package io.astra.apps.stock;

import io.astra.spi.doc.Document;

import java.math.BigDecimal;

/** How the documents behind a recipe are read, by the hook that checks them and the expander that uses them. */
final class Recipes {

    static final String DOCTYPE = "Recipe";

    /** More sizes than any item is sold in; an item has at most one active recipe for each. */
    static final int MAX_SIZES = 1000;

    private Recipes() { }

    /** A size code as a recipe stores it: trimmed, and empty for none. */
    static String size(String given) { return given == null ? "" : given.strip(); }

    static boolean stocked(Document item) { return "true".equals(item.getString("stocked")); }

    /** The value of a Float field, which the kernel keeps as a number or as text that is one; null when it is empty. */
    static BigDecimal number(Object value) {
        return value == null || value.toString().isBlank() ? null : new BigDecimal(value.toString());
    }
}

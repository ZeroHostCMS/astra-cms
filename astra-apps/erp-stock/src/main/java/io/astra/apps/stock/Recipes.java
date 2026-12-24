package io.astra.apps.stock;

import io.astra.spi.doc.Document;
import io.astra.spi.doc.DocumentService;

import java.math.BigDecimal;
import java.text.Normalizer;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** How the documents behind a recipe are read, by the hook that checks them and the expander that uses them. */
final class Recipes {

    static final String DOCTYPE = "Recipe";

    /** More sizes than any item is sold in; an item has at most one active recipe for each. */
    private static final int MAX_SIZES = 1000;

    private Recipes() { }

    /** A size code as a recipe stores and shows it: trimmed, and empty for none. */
    static String size(String given) { return given == null ? "" : given.strip(); }

    /**
     * What two spellings of one size have in common: "l" and "L" are one, and so is "Lớn" typed on a Mac or on a phone.
     * Going through upper case also joins letters with more than one lower-case form; the language of the server plays no part.
     */
    static String sizeKey(String given) {
        String composed = Normalizer.normalize(size(given), Normalizer.Form.NFC);
        return Normalizer.normalize(composed.toUpperCase(Locale.ROOT).toLowerCase(Locale.ROOT), Normalizer.Form.NFC);
    }

    /**
     * The recipes in use for an item, one for each size, read with one query. Only submitted ones: an overlay may give
     * {@code active} a default, and then drafts hold it too.
     */
    static List<Document> active(DocumentService docs, String item) {
        return docs.find(DOCTYPE, Map.of("item", item, "active", "true", "docstatus", "1"), MAX_SIZES);
    }

    static boolean stocked(Document item) { return "true".equals(item.getString("stocked")); }

    /** The value of a Float field, which the kernel keeps as a number or as text that is one; null when it is empty. */
    static BigDecimal number(Object value) {
        return value == null || value.toString().isBlank() ? null : new BigDecimal(value.toString());
    }
}

package io.astra.spi.doctype;

import io.astra.spi.i18n.InvalidArgumentException;
import io.astra.spi.i18n.Message;
import io.astra.spi.money.Money;

import java.util.List;
import java.util.Set;

/**
 * One field of a DocType. {@code options} holds the Select choices or the target DocType for Link/Table.
 * A Table field names exactly one DocType of {@code kind: child}, whose fields say what a row holds.
 * {@code projected} marks fields the storage layer should expose as indexed relational columns.
 * {@code pii} marks personal data (PDPL/GDPR): it is masked wherever data leaves for an AI model.
 *
 * <p>{@code materialised} ({@code projected: materialised} in YAML) goes further: the value is copied into a
 * typed column of its own, so range filters ({@code > < >= <=}) can use an index under row-level security,
 * which an expression on the JSON cannot (casts and {@code numeric} comparisons are not leakproof). Allowed for
 * Currency (stored as bigint ten-thousandths, enough for every ISO 4217 currency), Int, Float, Date, Datetime and Check.
 *
 * <p>{@code translatable} (Data and Text only) keeps one text per language of the tenant; the value in {@code data} is
 * the one in the tenant's default language.
 *
 * <p>The currency of a Currency field is {@code currency} (a fixed ISO 4217 code), or the code held by the document's
 * field {@code currencyField}, or, when neither is declared, the tenant's base currency.
 */
public record FieldDefinition(
        String name,
        FieldType type,
        String label,
        boolean required,
        boolean readOnly,
        boolean inList,
        boolean projected,
        List<String> options,
        Object defaultValue,
        boolean pii,
        boolean materialised,
        boolean translatable,
        String currency,
        String currencyField) {

    /** Field types a materialised projection supports. */
    public static final Set<FieldType> MATERIALISABLE =
            Set.of(FieldType.CURRENCY, FieldType.INT, FieldType.FLOAT, FieldType.DATE, FieldType.DATETIME, FieldType.CHECK);

    public FieldDefinition {
        if (name == null || name.isBlank()) throw new IllegalArgumentException("field name is required");
        if (type == null) throw new IllegalArgumentException("field type is required for " + name);
        if (materialised && !MATERIALISABLE.contains(type)) {
            throw new InvalidArgumentException(Message.of("doctype.field.projection-type", "field", name, "type", type));
        }
        if (translatable && type != FieldType.DATA && type != FieldType.TEXT) {
            throw new InvalidArgumentException(Message.of("doctype.field.translatable-type", "field", name, "type", type));
        }
        if ((currency != null || currencyField != null) && type != FieldType.CURRENCY) {
            throw new InvalidArgumentException(Message.of("doctype.field.currency-type", "field", name, "type", type));
        }
        if (currency != null && currencyField != null) {
            throw new InvalidArgumentException(Message.of("doctype.field.currency-twice", "field", name));
        }
        if (type == FieldType.TABLE) {
            if (options == null || options.size() != 1) throw new InvalidArgumentException(Message.of("doctype.table.options", "field", name));
            if (projected || pii || defaultValue != null) throw new InvalidArgumentException(Message.of("doctype.table.attributes", "field", name));
        }
        if (currency != null) Money.currency(currency);   // refuses a code that ISO 4217 does not know
        projected = projected || materialised;
        options = options == null ? List.of() : List.copyOf(options);
        label = label == null ? name : label;
    }

    /** A field in one language, with amounts in the tenant's base currency. */
    public FieldDefinition(String name, FieldType type, String label, boolean required, boolean readOnly, boolean inList,
                           boolean projected, List<String> options, Object defaultValue, boolean pii, boolean materialised) {
        this(name, type, label, required, readOnly, inList, projected, options, defaultValue, pii, materialised, false, null, null);
    }

    public FieldDefinition(String name, FieldType type, String label, boolean required, boolean readOnly, boolean inList,
                           boolean projected, List<String> options, Object defaultValue, boolean pii) {
        this(name, type, label, required, readOnly, inList, projected, options, defaultValue, pii, false);
    }
}

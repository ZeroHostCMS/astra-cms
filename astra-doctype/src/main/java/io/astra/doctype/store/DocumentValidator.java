package io.astra.doctype.store;

import io.astra.spi.doc.DocValidationException;
import io.astra.spi.doc.Document;
import io.astra.spi.doctype.DocTypeDefinition;
import io.astra.spi.doctype.FieldDefinition;
import io.astra.spi.doctype.FieldType;
import io.astra.spi.i18n.InvalidArgumentException;
import io.astra.spi.i18n.Message;
import io.astra.spi.money.Money;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Currency;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Supplier;

/** Validates a document against its DocType: unknown fields, required fields, Select options, defaults, types, money, rows. */
final class DocumentValidator {

    private DocumentValidator() { }

    /** Read-only fields are owned by the kernel and hooks; callers may not write them. */
    static void rejectReadOnly(DocTypeDefinition def, Map<String, Object> input) {
        List<Message> errors = new ArrayList<>();
        for (String key : input.keySet()) {
            def.field(key).filter(FieldDefinition::readOnly)
                    .ifPresent(f -> errors.add(Message.of("doctype.field.read-only", "field", f.name())));
        }
        if (!errors.isEmpty()) throw DocValidationException.of(errors);
    }

    static final int MAX_ATTACHMENT_BYTES = 1 << 20;

    /** Digits before the decimal point: an amount in ten-thousandths then fits a long, as projected columns keep it. */
    static final int MAX_AMOUNT_DIGITS = 14;

    private static void checkAttachment(String field, Object value, List<Message> errors) {
        try {
            int size = java.util.Base64.getDecoder().decode(value.toString()).length;
            if (size > MAX_ATTACHMENT_BYTES) errors.add(Message.of("doctype.field.too-large", "field", field, "max", MAX_ATTACHMENT_BYTES));
        } catch (IllegalArgumentException e) {
            errors.add(Message.of("doctype.field.not-base64", "field", field));
        }
    }

    /**
     * Checks the document's fields, then the rows of its Table fields; an error in a row names the field as
     * {@code lines[2].qty}, counting rows from 0.
     *
     * @param children the DocType of a Table field's rows, by name
     * @param base     the tenant's base currency: what an empty CurrencyCode field stands for
     * @param before   the wrong values the document held before this write ({@link TypedValues#wrong}), which may stay
     */
    static void applyDefaultsAndValidate(DocTypeDefinition def, Document doc, Function<String, DocTypeDefinition> children, Supplier<Currency> base,
                                         Map<String, Object> before) {
        List<Message> errors = new ArrayList<>();
        Supplier<Currency> baseCurrency = once(base);
        Set<String> unknownCurrencies = check(def, doc.data(), Map.of(), Set.of(), "", baseCurrency, errors);
        for (FieldDefinition table : def.tables()) {
            Object value = doc.get(table.name());
            List<Map<String, Object>> rows = ChildRows.of(table, value, errors);
            if (table.required() && (value == null || value instanceof List<?> list && list.isEmpty())) {
                errors.add(Message.of("doctype.field.required", "field", table.name()));
            }
            DocTypeDefinition child = children.apply(table.options().getFirst());
            for (int i = 0; i < rows.size(); i++) {
                check(child, rows.get(i), doc.data(), unknownCurrencies, ChildRows.at(table, i), baseCurrency, errors);
            }
        }
        TypedValues.check(def, doc.data(), children, () -> before, errors);
        if (!errors.isEmpty()) throw DocValidationException.of(errors);
    }

    /** Asks only when needed and only once: inside a transaction the tenant's settings may be read again for every amount of every row. */
    private static Supplier<Currency> once(Supplier<Currency> base) {
        Currency[] known = new Currency[1];
        return () -> known[0] == null ? known[0] = base.get() : known[0];
    }

    /**
     * Fills in defaults and checks one set of fields: a document's, or a row's.
     *
     * @param parent        for a row, the document it belongs to, which may hold the row's currency
     * @param parentUnknown the parent's currency fields that hold no currency: reported there, not again in every row
     * @param at            what goes before a field's name in an error
     * @return the currency fields that hold no known currency
     */
    private static Set<String> check(DocTypeDefinition def, Map<String, Object> data, Map<String, Object> parent, Set<String> parentUnknown,
                                     String at, Supplier<Currency> base, List<Message> errors) {
        String reserved = def.child() ? DocTypeDefinition.ROW_ID : Document.TRANSLATIONS;
        for (String key : data.keySet()) {
            if (def.field(key).isEmpty() && !key.equals(reserved)) errors.add(Message.of("doctype.field.unknown", "field", at + key, "doctype", def.name()));
        }
        for (FieldDefinition f : def.fields()) {
            if (f.type() == FieldType.TABLE) continue;
            Object value = data.get(f.name());
            if (value == null && f.defaultValue() != null) {
                data.put(f.name(), f.defaultValue());
                value = f.defaultValue();
            }
            if (f.type() == FieldType.CURRENCY_CODE && (value == null || value.toString().isBlank())) {
                value = base.get().getCurrencyCode();
                data.put(f.name(), value);
            }
            if (f.required() && (value == null || value.toString().isBlank())) {
                errors.add(Message.of("doctype.field.required", "field", at + f.name()));
            }
            if (value != null && f.type() == FieldType.ATTACH) checkAttachment(at + f.name(), value, errors);
            if (value != null && !f.options().isEmpty() && f.type() == FieldType.SELECT
                    && !f.options().contains(value.toString())) {
                errors.add(Message.of("doctype.field.not-an-option", "field", at + f.name(), "options", f.options()));
            }
        }
        return checkMoney(def, data, parent, parentUnknown, at, base, errors);
    }

    /** Codes must be ISO 4217 and amounts expressible in their currency: nothing is rounded behind the caller's back. */
    private static Set<String> checkMoney(DocTypeDefinition def, Map<String, Object> data, Map<String, Object> parent, Set<String> parentUnknown,
                                          String at, Supplier<Currency> base, List<Message> errors) {
        Set<String> unknown = new HashSet<>();
        for (FieldDefinition f : def.fields()) {
            Object code = data.get(f.name());
            if (f.type() != FieldType.CURRENCY_CODE || code == null) continue;
            try {
                Money.currency(code.toString());
            } catch (InvalidArgumentException e) {
                unknown.add(f.name());
                errors.add(Message.of("money.currency.unknown", "field", at + f.name(), "value", code));
            }
        }
        for (FieldDefinition f : def.fields()) {
            Object value = data.get(f.name());
            if (f.type() != FieldType.CURRENCY || value == null || value.toString().isBlank()) continue;
            boolean own = f.currencyField() == null || def.field(f.currencyField()).isPresent();
            if ((own ? unknown : parentUnknown).contains(f.currencyField() == null ? "" : f.currencyField())) continue;
            BigDecimal amount;
            try {
                String text = value.toString().trim();
                if (text.length() > 100) throw new NumberFormatException();
                amount = new BigDecimal(text);
            } catch (NumberFormatException e) {
                errors.add(Message.of("doctype.field.not-an-amount", "field", at + f.name(), "value", value));
                continue;
            }
            // Before anything writes the number out: 1e60000000 is short to send and takes a gigabyte to expand.
            if ((long) amount.precision() - amount.scale() > MAX_AMOUNT_DIGITS || amount.scale() > 100) {
                errors.add(Message.of("doctype.field.amount-out-of-range", "field", at + f.name(), "value", value, "digits", MAX_AMOUNT_DIGITS));
                continue;
            }
            Currency currency = def.currencyOf(f.name(), own ? data : parent, base);
            if (!Money.fits(amount, currency)) {
                errors.add(Message.of("doctype.field.too-precise", "field", at + f.name(), "amount", amount.toPlainString(),
                        "currency", currency.getCurrencyCode(), "digits", currency.getDefaultFractionDigits()));
            }
        }
        return unknown;
    }
}

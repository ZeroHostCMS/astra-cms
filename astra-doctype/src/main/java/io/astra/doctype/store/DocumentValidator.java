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
import java.util.function.Supplier;

/** Validates a document against its DocType: unknown fields, required fields, Select options, defaults, money. */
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

    private static void checkAttachment(FieldDefinition f, Object value, List<Message> errors) {
        try {
            int size = java.util.Base64.getDecoder().decode(value.toString()).length;
            if (size > MAX_ATTACHMENT_BYTES) errors.add(Message.of("doctype.field.too-large", "field", f.name(), "max", MAX_ATTACHMENT_BYTES));
        } catch (IllegalArgumentException e) {
            errors.add(Message.of("doctype.field.not-base64", "field", f.name()));
        }
    }

    /** @param base the tenant's base currency: what an empty CurrencyCode field stands for */
    static void applyDefaultsAndValidate(DocTypeDefinition def, Document doc, Supplier<Currency> base) {
        List<Message> errors = new ArrayList<>();

        for (String key : doc.data().keySet()) {
            if (def.field(key).isEmpty() && !key.equals(Document.TRANSLATIONS)) errors.add(Message.of("doctype.field.unknown", "field", key, "doctype", def.name()));
        }
        for (FieldDefinition f : def.fields()) {
            Object value = doc.get(f.name());
            if (value == null && f.defaultValue() != null) {
                doc.set(f.name(), f.defaultValue());
                value = f.defaultValue();
            }
            if (f.type() == FieldType.CURRENCY_CODE && (value == null || value.toString().isBlank())) {
                value = base.get().getCurrencyCode();
                doc.set(f.name(), value);
            }
            if (f.required() && (value == null || value.toString().isBlank())) {
                errors.add(Message.of("doctype.field.required", "field", f.name()));
            }
            if (value != null && f.type() == FieldType.ATTACH) checkAttachment(f, value, errors);
            if (value != null && !f.options().isEmpty() && f.type() == FieldType.SELECT
                    && !f.options().contains(value.toString())) {
                errors.add(Message.of("doctype.field.not-an-option", "field", f.name(), "options", f.options()));
            }
        }
        checkMoney(def, doc, base, errors);
        if (!errors.isEmpty()) throw DocValidationException.of(errors);
    }

    /** Codes must be ISO 4217 and amounts expressible in their currency: nothing is rounded behind the caller's back. */
    private static void checkMoney(DocTypeDefinition def, Document doc, Supplier<Currency> base, List<Message> errors) {
        Set<String> unknown = new HashSet<>();
        for (FieldDefinition f : def.fields()) {
            Object code = doc.get(f.name());
            if (f.type() != FieldType.CURRENCY_CODE || code == null) continue;
            try {
                Money.currency(code.toString());
            } catch (InvalidArgumentException e) {
                unknown.add(f.name());
                errors.add(Message.of("money.currency.unknown", "field", f.name(), "value", code));
            }
        }
        for (FieldDefinition f : def.fields()) {
            Object value = doc.get(f.name());
            if (f.type() != FieldType.CURRENCY || value == null || value.toString().isBlank() || unknown.contains(f.currencyField())) continue;
            BigDecimal amount;
            try {
                amount = new BigDecimal(value.toString().trim());
            } catch (NumberFormatException e) {
                errors.add(Message.of("doctype.field.not-an-amount", "field", f.name(), "value", value));
                continue;
            }
            Currency currency = def.currencyOf(f.name(), doc.data(), base);
            if (!Money.fits(amount, currency)) {
                errors.add(Message.of("doctype.field.too-precise", "field", f.name(), "amount", amount.toPlainString(),
                        "currency", currency.getCurrencyCode(), "digits", currency.getDefaultFractionDigits()));
            }
        }
    }
}

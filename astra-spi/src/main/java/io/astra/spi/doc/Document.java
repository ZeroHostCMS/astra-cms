package io.astra.spi.doc;

import io.astra.spi.money.Money;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Currency;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;

/**
 * A document is one record of a DocType. Core metadata lives in dedicated fields; the DocType's
 * declared fields live in {@link #data()}. Hooks may mutate {@code data} before save.
 */
public final class Document {

    /** Reserved key of {@link #data()}: translations of translatable fields, language → field → text. */
    public static final String TRANSLATIONS = "_i18n";

    private final String doctype;
    private String name;
    private int docstatus;
    private String owner;
    private Instant createdAt;
    private Instant modifiedAt;
    private int version;
    private String amendedFrom;
    private final Map<String, Object> data;
    private Function<String, Currency> currencies;

    public Document(String doctype, Map<String, Object> data) {
        this.doctype = doctype;
        this.data = data == null ? new LinkedHashMap<>() : new LinkedHashMap<>(data);
    }

    public String doctype() { return doctype; }
    public String name() { return name; }
    public int docstatus() { return docstatus; }
    public String owner() { return owner; }
    public Instant createdAt() { return createdAt; }
    public Instant modifiedAt() { return modifiedAt; }
    public int version() { return version; }
    /** The cancelled document this draft amends, or null. */
    public String amendedFrom() { return amendedFrom; }
    public Map<String, Object> data() { return data; }

    public Object get(String field) { return data.get(field); }
    public String getString(String field) { Object v = data.get(field); return v == null ? null : v.toString(); }

    /**
     * The amount of a Currency field in the currency its DocType declares for it (a fixed code, another field, or the
     * tenant's base currency); null when the field is empty. Rounded to what the currency can express: a document from
     * before that was checked may hold more decimals. Only for documents the kernel loaded or is saving.
     */
    public Money money(String field) {
        Object v = data.get(field);
        if (v == null || v.toString().isBlank()) return null;
        return Money.rounded(new BigDecimal(v.toString()), currencyOf(field));
    }

    /** The currency of a Currency field, also when the field is still empty. */
    public Currency currencyOf(String field) {
        if (currencies == null) throw new IllegalStateException("this " + doctype + " was not loaded by the kernel; its currencies are unknown");
        return currencies.apply(field);
    }

    /** Set by the kernel: how to find a field's currency in this document. */
    public Document currencies(Function<String, Currency> currencies) { this.currencies = currencies; return this; }

    /** The text of a translatable field in {@code locale}, when somebody wrote one; {@link #get} has the default language's. */
    public Optional<String> translation(Locale locale, String field) {
        if (!(data.get(TRANSLATIONS) instanceof Map<?, ?> all)) return Optional.empty();
        for (String tag : new String[] {locale.toLanguageTag(), locale.getLanguage()}) {
            if (all.get(tag) instanceof Map<?, ?> texts && texts.get(field) != null) return Optional.of(texts.get(field).toString());
        }
        return Optional.empty();
    }

    public Document set(String field, Object value) { data.put(field, value); return this; }

    public Document name(String name) { this.name = name; return this; }
    public Document docstatus(int docstatus) { this.docstatus = docstatus; return this; }
    public Document owner(String owner) { this.owner = owner; return this; }
    public Document createdAt(Instant t) { this.createdAt = t; return this; }
    public Document modifiedAt(Instant t) { this.modifiedAt = t; return this; }
    public Document version(int version) { this.version = version; return this; }
    public Document amendedFrom(String name) { this.amendedFrom = name; return this; }
}

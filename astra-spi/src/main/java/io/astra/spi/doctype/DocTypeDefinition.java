package io.astra.spi.doctype;

import io.astra.spi.i18n.InvalidArgumentException;
import io.astra.spi.i18n.Message;
import io.astra.spi.money.Money;

import java.util.Currency;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Metadata that fully describes a kind of business record. Everything else (storage, REST, hooks,
 * permissions) derives from this. With {@code segregationOfDuties}, the user who created a document
 * may not submit it (SOX-style maker/checker). With {@code globalTransaction} ({@code transaction: global}),
 * submit and cancel run inside a distributed transaction that hooks can add AT and TCC branches to.
 * A {@code kind: child} describes the rows of other DocTypes' Table fields: it has no documents, permissions, names or
 * lifecycle of its own, and whoever may read or write the document may read or write its rows.
 * {@code translations} name the DocType, its fields and Select values in other languages. Loaded from YAML
 * contributed by apps; immutable once registered.
 */
public record DocTypeDefinition(
        String name,
        String module,
        String kind,
        boolean submittable,
        Naming naming,
        List<FieldDefinition> fields,
        List<PermissionRule> permissions,
        boolean segregationOfDuties,
        boolean globalTransaction,
        boolean partitionedByMonth,
        Map<Locale, Translation> translations) {

    /** The DocType in one language: its own name for people, and its fields'. Stored values are never translated. */
    public record Translation(String label, Map<String, FieldTranslation> fields) {
        public Translation {
            fields = fields == null ? Map.of() : Map.copyOf(fields);
        }
    }

    /** A field in one language; {@code options} maps a stored Select value to what people read. */
    public record FieldTranslation(String label, Map<String, String> options) {
        public FieldTranslation {
            options = options == null ? Map.of() : Map.copyOf(options);
        }
    }

    public static final String CHILD = "child";

    /** Reserved field of every row, set by the kernel: it stays the same while the row is edited or moved. */
    public static final String ROW_ID = "row_id";

    public DocTypeDefinition {
        if (name == null || name.isBlank()) throw new IllegalArgumentException("doctype name is required");
        kind = kind == null ? "transaction" : kind;
        naming = naming == null ? Naming.AUTO : naming;
        fields = fields == null ? List.of() : List.copyOf(fields);
        permissions = permissions == null ? List.of() : List.copyOf(permissions);
        if (partitionedByMonth && !"transaction".equals(kind)) {
            throw new IllegalArgumentException("DocType " + name + ": partition: month is for kind: transaction "
                    + "(master data stays in one table so a lookup by name reads one index)");
        }
        translations = translations == null ? Map.of() : Map.copyOf(translations);
        if (CHILD.equals(kind)) requireRowsOnly(name, submittable, naming, fields, permissions, segregationOfDuties, globalTransaction);
        for (FieldDefinition f : fields) {
            if (f.currencyField() == null) continue;
            // A row may take its currency from the document it is in, which only the registry can check.
            if (CHILD.equals(kind) && fields.stream().noneMatch(c -> c.name().equals(f.currencyField()))) continue;
            if (fields.stream().noneMatch(c -> c.name().equals(f.currencyField()) && c.type() == FieldType.CURRENCY_CODE)) {
                throw new InvalidArgumentException(Message.of("doctype.field.currency-field-type", "field", f.name(), "currency_field", f.currencyField()));
            }
        }
    }

    /**
     * Without month partitioning ({@code partition: month}): the document lives in the shared {@code astra_doc}.
     * With it: in {@code astra_doc_txn}, partitioned by the month of {@code created_at}, so old months can be
     * vacuumed, detached and archived on their own. For high-volume transaction DocTypes (orders, waybills).
     */
    public DocTypeDefinition(String name, String module, String kind, boolean submittable, Naming naming,
                             List<FieldDefinition> fields, List<PermissionRule> permissions,
                             boolean segregationOfDuties, boolean globalTransaction) {
        this(name, module, kind, submittable, naming, fields, permissions, segregationOfDuties, globalTransaction, false, Map.of());
    }

    private static void requireRowsOnly(String name, boolean submittable, Naming naming, List<FieldDefinition> fields,
                                        List<PermissionRule> permissions, boolean segregationOfDuties, boolean globalTransaction) {
        if (submittable || naming.byField() || naming.bySeries() || !permissions.isEmpty() || segregationOfDuties || globalTransaction) {
            throw new InvalidArgumentException(Message.of("doctype.child.document-attributes", "doctype", name));
        }
        for (FieldDefinition f : fields) {
            if (f.name().equals(ROW_ID)) throw new InvalidArgumentException(Message.of("doctype.child.reserved", "field", f.name(), "doctype", name));
            if (f.projected() || f.translatable() || f.type() == FieldType.TABLE || f.type() == FieldType.ATTACH) {
                throw new InvalidArgumentException(Message.of("doctype.child.field", "field", f.name(), "doctype", name));
            }
        }
    }

    /** Whether this describes rows inside other documents rather than documents. */
    public boolean child() { return CHILD.equals(kind); }

    /** The Table fields: each holds rows of the child DocType in its {@code options}. */
    public List<FieldDefinition> tables() {
        return fields.stream().filter(f -> f.type() == FieldType.TABLE).toList();
    }

    /** What people call this DocType in {@code locale}; its name when nobody translated it. */
    public String label(Locale locale) {
        return translated(locale, Translation::label).orElse(name);
    }

    /** The field's label in {@code locale}, else the label it was declared with. */
    public String fieldLabel(String fieldName, Locale locale) {
        return translated(locale, t -> t.fields().containsKey(fieldName) ? t.fields().get(fieldName).label() : null)
                .or(() -> field(fieldName).map(FieldDefinition::label)).orElse(fieldName);
    }

    /** What people read for a Select value in {@code locale}, else the stored value itself. */
    public String optionLabel(String fieldName, String value, Locale locale) {
        return translated(locale, t -> t.fields().containsKey(fieldName) ? t.fields().get(fieldName).options().get(value) : null).orElse(value);
    }

    /** From the translation for exactly {@code locale}, else for its language without region. */
    private Optional<String> translated(Locale locale, Function<Translation, String> part) {
        return Optional.ofNullable(translations.get(locale)).map(part)
                .or(() -> Optional.ofNullable(translations.get(Locale.of(locale.getLanguage()))).map(part));
    }

    /** The currency of a Currency field in a document holding {@code data}; {@code base} is the tenant's own. */
    public Currency currencyOf(String fieldName, Map<String, Object> data, Supplier<Currency> base) {
        FieldDefinition f = field(fieldName).filter(d -> d.type() == FieldType.CURRENCY)
                .orElseThrow(() -> new IllegalArgumentException(fieldName + " is not a Currency field of " + name));
        if (f.currency() != null) return Currency.getInstance(f.currency());
        Object code = f.currencyField() == null ? null : data.get(f.currencyField());
        return code == null || code.toString().isBlank() ? base.get() : Money.currency(code.toString());
    }

    /** Whether any field keeps one text per language. */
    public boolean translatable() {
        return fields.stream().anyMatch(FieldDefinition::translatable);
    }

    public Optional<FieldDefinition> field(String fieldName) {
        return fields.stream().filter(f -> f.name().equals(fieldName)).findFirst();
    }

    /**
     * How document names are assigned: from a field value, from a cluster-safe series
     * such as {@code ART-.#####}, or a random identifier.
     *
     * <p>A {@code gapless} series (the default) numbers documents strictly in commit order with no gaps, by
     * locking the series counter until the creating transaction commits; creations of one series in one
     * tenant therefore run one at a time. With {@code gapless: false} each kernel instance takes numbers from
     * a block it reserved in its own short transaction: no lock is held while the document is written, at the
     * price of gaps (unused numbers of a block when an instance stops, rolled-back creations) and of numbers
     * that interleave across instances. Use it for high-volume documents (orders, waybills), not for
     * documents whose numbering must be continuous (accounting vouchers).
     */
    public record Naming(String field, String series, boolean gapless) {
        public static final Naming AUTO = new Naming(null, null);

        public Naming(String field, String series) {
            this(field, series, true);
        }

        public boolean byField() { return field != null && !field.isBlank(); }
        public boolean bySeries() { return series != null && !series.isBlank(); }
    }
}
